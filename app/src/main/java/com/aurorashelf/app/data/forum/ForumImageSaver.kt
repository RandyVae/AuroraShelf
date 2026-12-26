package com.aurorashelf.app.data.forum

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.core.net.toUri
import com.aurorashelf.app.data.resilience.AuroraHttpClient
import com.aurorashelf.app.ui.CoverImageLoader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Whether the forum page's cookies may be forwarded to [imageUrl].
 *
 * Forum posts embed images hosted on third-party CDNs, so the page cookie must never leave the
 * page's own host. Forwarding is allowed only when both URLs are absolute HTTPS URLs and their
 * hosts match exactly (case-insensitive). Port and path are deliberately ignored because HTTP
 * cookies are scoped by host rather than port. Embedded `data:` images, plain-HTTP images,
 * sibling subdomains, relative URLs, and malformed input are all rejected.
 *
 * This function intentionally stays free of Android APIs so it can be covered by a plain JVM
 * unit test.
 */
internal fun shouldForwardCookies(pageUrl: String, imageUrl: String): Boolean {
    val pageHost = httpsHostOrNull(pageUrl) ?: return false
    val imageHost = httpsHostOrNull(imageUrl) ?: return false
    return pageHost.equals(imageHost, ignoreCase = true)
}

private fun httpsHostOrNull(url: String): String? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (uri.scheme?.equals("https", ignoreCase = true) != true) return null
    return uri.host?.takeIf { host -> host.isNotBlank() }
}

internal data class ForumImageRequest(
    val imageUrl: String,
    val pageUrl: String,
    val userAgent: String,
    val cookies: String?,
)

internal data class BatchImageSaveResult(
    val total: Int,
    val succeeded: Int,
    val failed: Int,
)

internal fun deduplicateForumImageUrls(urls: List<String>): List<String> {
    val seen = LinkedHashSet<String>()
    for (raw in urls) {
        val trimmed = raw.trim()
        if (trimmed.startsWith("https://", ignoreCase = true)) {
            val canonical = if (!trimmed.contains('?') && !trimmed.contains('#')) {
                trimmed.trimEnd('/')
            } else {
                trimmed
            }
            seen.add(canonical)
        } else if (trimmed.startsWith("data:image/", ignoreCase = true)) {
            seen.add(trimmed)
        }
    }
    return seen.toList()
}

/** Saves forum images without decoding them, preserving GIF/WebP animation and avoiding bitmap OOMs. */
internal class ForumImageSaver(
    context: Context,
    private val client: OkHttpClient = AuroraHttpClient.standardClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build(),
) {
    private val applicationContext = context.applicationContext
    private val resolver = applicationContext.contentResolver

    suspend fun save(request: ForumImageRequest): Result<Uri> = withContext(Dispatchers.IO) {
        runCatching {
            when {
                request.imageUrl.startsWith("data:image/", ignoreCase = true) -> saveDataUrl(request.imageUrl)
                request.imageUrl.startsWith("https://", ignoreCase = true) -> saveRemoteImage(request)
                else -> throw IOException("仅支持 HTTPS 或页面内嵌图片")
            }
        }
    }

    suspend fun saveBatch(
        requests: List<ForumImageRequest>,
        onProgress: (completed: Int, total: Int, succeeded: Int) -> Unit = { _, _, _ -> },
    ): BatchImageSaveResult = withContext(Dispatchers.IO) {
        val uniqueRequests = requests.distinctBy { it.imageUrl }
        val total = uniqueRequests.size
        if (total == 0) return@withContext BatchImageSaveResult(total = 0, succeeded = 0, failed = 0)
        var succeeded = 0
        var completed = 0
        for (req in uniqueRequests) {
            if (save(req).isSuccess) {
                succeeded += 1
            }
            completed += 1
            onProgress(completed, total, succeeded)
        }
        BatchImageSaveResult(total = total, succeeded = succeeded, failed = total - succeeded)
    }

    private fun saveRemoteImage(request: ForumImageRequest): Uri {
        val noRedirectClient = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        var currentUrl = request.imageUrl
        var redirects = 0
        while (true) {
            if (!currentUrl.startsWith("https://", ignoreCase = true)) {
                throw IOException("已拒绝非 HTTPS 图片重定向")
            }
            val safeCookies = request.cookies?.takeIf {
                it.isNotBlank() && shouldForwardCookies(request.pageUrl, currentUrl)
            }
            val safeReferer = request.pageUrl.substringBefore('#')
            val networkRequest = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", request.userAgent)
                .header("Referer", safeReferer)
                .apply { safeCookies?.let { header("Cookie", it) } }
                .build()

            noRedirectClient.newCall(networkRequest).execute().use { response ->
                if (response.code in listOf(301, 302, 303, 307, 308)) {
                    if (redirects >= MAX_IMAGE_REDIRECTS) {
                        throw IOException("图片重定向次数过多")
                    }
                    val location = response.header("Location")?.takeIf { it.isNotBlank() }
                        ?: throw IOException("图片重定向缺少目标地址")
                    currentUrl = runCatching { URI(currentUrl).resolve(location).toString() }
                        .getOrElse { throw IOException("无效的图片重定向地址", it) }
                    redirects += 1
                    return@use
                }
                if (!response.isSuccessful) throw IOException("图片服务器返回 ${response.code}")
                return saveResponse(response, currentUrl, safeReferer)
            }
        }
    }

    private fun saveResponse(response: Response, imageUrl: String, referer: String): Uri {
        val body = response.body ?: throw IOException("图片服务器未返回内容")
        val declaredLength = body.contentLength()
        if (declaredLength > MAX_IMAGE_BYTES) throw IOException("图片超过 40 MB，已取消保存")
        val peek = runCatching { response.peekBody(16L).bytes() }.getOrNull()
        val maybeEncrypted = peek != null &&
            CoverImageLoader.isCandidateCiphertext(peek) &&
            declaredLength <= MAX_DECRYPT_BUFFER_BYTES
        if (maybeEncrypted) {
            val raw = body.bytes()
            if (raw.size.toLong() > MAX_IMAGE_BYTES) throw IOException("图片超过 40 MB，已取消保存")
            val decoded = CoverImageLoader.decryptPayloadIfNeeded(raw, imageUrl, referer)
            val mimeType = CoverImageLoader.sniffImageMimeType(decoded)
                ?: resolveMimeType(body.contentType()?.toString(), imageUrl)
            return ByteArrayInputStream(decoded).use { input -> saveStream(input, mimeType) }
        }
        val mimeType = resolveMimeType(body.contentType()?.toString(), imageUrl)
        return body.byteStream().use { input -> saveStream(input, mimeType) }
    }

    private fun saveDataUrl(dataUrl: String): Uri {
        val separator = dataUrl.indexOf(',')
        if (separator <= 0 || !dataUrl.substring(0, separator).contains(";base64", ignoreCase = true)) {
            throw IOException("无法识别页面内嵌图片")
        }
        val metadata = dataUrl.substring(5, separator)
        val mimeType = metadata.substringBefore(';').lowercase()
        if (!mimeType.startsWith("image/")) throw IOException("长按内容不是图片")
        val encoded = dataUrl.substring(separator + 1)
        if (encoded.length > MAX_BASE64_CHARACTERS) throw IOException("图片超过 40 MB，已取消保存")
        val bytes = runCatching { Base64.decode(encoded, Base64.DEFAULT) }
            .getOrElse { throw IOException("页面内嵌图片已损坏", it) }
        return ByteArrayInputStream(bytes).use { input -> saveStream(input, mimeType) }
    }

    private fun saveStream(input: InputStream, mimeType: String): Uri {
        val displayName = createDisplayName(mimeType)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveToMediaStore(input, displayName, mimeType)
        } else {
            saveToLegacyGallery(input, displayName, mimeType)
        }
    }

    private fun saveToMediaStore(input: InputStream, displayName: String, mimeType: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/AuroraShelf")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("无法创建相册文件")
        try {
            resolver.openOutputStream(uri, "w")?.use { output -> copyWithLimit(input, output) }
                ?: throw IOException("无法写入相册文件")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } catch (failure: Throwable) {
            resolver.delete(uri, null, null)
            throw failure
        }
    }

    @Suppress("DEPRECATION")
    private fun saveToLegacyGallery(input: InputStream, displayName: String, mimeType: String): Uri {
        val directory = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            "AuroraShelf",
        )
        if (!directory.exists() && !directory.mkdirs()) throw IOException("无法创建相册目录")
        val imageFile = File(directory, displayName)
        FileOutputStream(imageFile).use { output -> copyWithLimit(input, output) }
        MediaScannerConnection.scanFile(
            applicationContext,
            arrayOf(imageFile.absolutePath),
            arrayOf(mimeType),
            null,
        )
        return Uri.fromFile(imageFile)
    }

    private fun copyWithLimit(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var totalBytes = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            totalBytes += read
            if (totalBytes > MAX_IMAGE_BYTES) throw IOException("图片超过 40 MB，已取消保存")
            output.write(buffer, 0, read)
        }
        if (totalBytes == 0L) throw IOException("图片内容为空")
    }

    internal companion object {
        private const val MAX_IMAGE_REDIRECTS = 5
        private const val MAX_IMAGE_BYTES = 40L * 1024L * 1024L
        private const val MAX_DECRYPT_BUFFER_BYTES = 16L * 1024L * 1024L
        private const val MAX_BASE64_CHARACTERS = MAX_IMAGE_BYTES * 4L / 3L + 8L

        internal fun resolveMimeType(contentType: String?, imageUrl: String): String {
            contentType?.substringBefore(';')?.trim()?.lowercase()
                ?.takeIf { it.startsWith("image/") }
                ?.let { return it }
            val extension = imageUrl.toUri().lastPathSegment
                ?.substringAfterLast('.', missingDelimiterValue = "")
                ?.lowercase()
                .orEmpty()
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                ?.takeIf { it.startsWith("image/") }
                ?: throw IOException("服务器返回的内容不是图片")
        }

        private val FILE_SEQUENCE = java.util.concurrent.atomic.AtomicInteger(0)

        internal fun createDisplayName(mimeType: String, timestamp: Long = System.currentTimeMillis()): String {
            val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
                ?: when (mimeType.lowercase()) {
                    "image/jpeg" -> "jpg"
                    "image/svg+xml" -> "svg"
                    else -> "img"
                }
            val seq = FILE_SEQUENCE.incrementAndGet() and 0xFFFF
            return "AuroraShelf_${timestamp}_${seq}.$extension"
        }
    }
}
