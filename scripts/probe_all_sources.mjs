import crypto from 'crypto';
import fs from 'fs';
import http from 'http';
import https from 'https';
import path from 'path';
import { execFile, execFileSync } from 'child_process';
import { fileURLToPath, URL } from 'url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const PROJECT_ROOT = path.resolve(__dirname, '..');

function loadLocalSecrets() {
  const secrets = {};
  const propsPath = path.join(PROJECT_ROOT, 'source-secrets.properties');
  if (fs.existsSync(propsPath)) {
    try {
      const content = fs.readFileSync(propsPath, 'utf8');
      for (const rawLine of content.split(/\r?\n/)) {
        const line = rawLine.trim();
        if (!line || line.startsWith('#')) continue;
        const eqIdx = line.indexOf('=');
        if (eqIdx <= 0) continue;
        const key = line.slice(0, eqIdx).trim();
        const val = line.slice(eqIdx + 1).trim();
        if (key && val) {
          secrets[key] = val;
        }
      }
    } catch (_) {
      // Ignore unreadable local properties file
    }
  }
  for (const key of [
    'PICACG_API_KEY',
    'PICACG_SIGNATURE_SECRET',
    'JM_TOKEN_SECRET',
    'JM_TOKEN_SECRET_2',
    'JM_DATA_SECRET',
  ]) {
    if (process.env[key] && process.env[key].trim()) {
      secrets[key] = process.env[key].trim();
    }
  }
  return secrets;
}

function buildPicacgHeaders(secrets, requestPath = 'categories', method = 'GET') {
  const apiKey = secrets.PICACG_API_KEY || '';
  const sigSecret = secrets.PICACG_SIGNATURE_SECRET || '';
  if (!apiKey) {
    return { headers: { 'app-channel': '3' }, hasApiKey: false };
  }
  const ts = String(Math.floor(Date.now() / 1000));
  const nonce = crypto.randomBytes(16).toString('hex');
  const headers = {
    'api-key': apiKey,
    'accept': 'application/vnd.picacomic.com.v1+json',
    'app-channel': '3',
    'time': ts,
    'nonce': nonce,
    'app-version': '2.2.1.3.3.4',
    'app-uuid': 'defaultUuid',
    'app-platform': 'android',
    'app-build-version': '45',
    'image-quality': 'original',
  };
  if (sigSecret) {
    const raw = `${requestPath}${ts}${nonce}${method}${apiKey}`.toLowerCase();
    headers.signature = crypto.createHmac('sha256', sigSecret).update(raw).digest('hex');
  }
  return { headers, hasApiKey: true };
}

function buildJmHeaders(secrets) {
  const tokenSecret = secrets.JM_TOKEN_SECRET || '';
  if (!tokenSecret) {
    return { headers: { Cookie: 'AVS=1', 'X-Requested-With': 'com.JMComic3.app' }, hasSecret: false };
  }
  const ts = String(Math.floor(Date.now() / 1000));
  const token = crypto.createHash('md5').update(`${ts}${tokenSecret}`).digest('hex');
  return {
    headers: {
      token,
      tokenparam: `${ts},2.1.2`,
      Cookie: 'AVS=1',
      'X-Requested-With': 'com.JMComic3.app',
    },
    hasSecret: true,
  };
}

const localSecrets = loadLocalSecrets();
const picacgCfg = buildPicacgHeaders(localSecrets, 'categories', 'GET');
const jmCfg = buildJmHeaders(localSecrets);

const sources = [
  // 视频源 (19)
  { type: '视频', id: 'huavod', name: '华视影院', url: 'https://huavod.com', referer: 'https://huavod.com/' },
  { type: '视频', id: 'huangguo', name: '黄果短剧', url: 'https://huangguoai.com/api/videos?page=1&size=20&sort=new', referer: 'https://huangguoai.com/', expectedAntiBot: true },
  { type: '视频', id: '91porn', name: '91视频', url: 'https://h1014.sol148.com/index.php', referer: 'https://h1014.sol148.com/' },
  { type: '视频', id: '91dongman', name: '91动漫', url: 'https://91dongman.net', referer: 'https://91dongman.net/' },
  { type: '视频', id: 'beeg', name: 'Beeg', url: 'https://beeg.com/api/v6/index/main/0/pc', referer: 'https://beeg.com/' },
  {
    type: '视频',
    id: '134x',
    name: '134X',
    url: 'https://134x.com/popular',
    referer: 'https://134x.com/',
  },
  { type: '视频', id: 'fanvide', name: 'fanvide', url: 'https://fans-video.com/', referer: 'https://fans-video.com/' },
  { type: '视频', id: 'xvideos', name: 'XVideos', url: 'https://www.xvideos.com/new/1/', referer: 'https://www.xvideos.com/' },
  { type: '视频', id: 'missav', name: 'MissAV', url: 'https://missav.media', referer: 'https://missav.media/', expectedAntiBot: true },
  { type: '视频', id: 'kissjav', name: 'KissJAV', url: 'https://kissjav.li', referer: 'https://kissjav.li/' },
  { type: '视频', id: '85po', name: '85po', url: 'https://www.85po.com/ja/latest-updates/', referer: 'https://www.85po.com/', expectedAntiBot: true },
  {
    type: '视频',
    id: 'pornhub',
    name: 'Pornhub',
    url: 'https://jp.pornhub.com/video?o=mv',
    headers: {
      'Cookie': 'age_verified=1; has_access=1; accessAgeDisclaimerPH=1; platform=mobile; bs=000000000000000022522ffa8ac94dcd; cookieConsent=3;',
    },
    referer: 'https://jp.pornhub.com/',
  },
  { type: '视频', id: 'tokyomotion', name: 'TOKYO Motion', url: 'https://www.tokyomotion.net', referer: 'https://www.tokyomotion.net/' },
  {
    type: '视频',
    id: 'spankbang',
    name: 'SpankBang',
    url: 'https://www.spankbang.com',
    headers: { 'Cookie': 'age_pass=1; pg_interstitial_v5=1; player_quality=1080; backend_version=main' },
    referer: 'https://www.spankbang.com/',
    expectedAntiBot: true,
  },
  { type: '视频', id: 'xhamster', name: 'xHamster', url: 'https://xhamster.com', referer: 'https://xhamster.com/', expectedAntiBot: true },
  { type: '视频', id: 'eporner', name: 'EPORNER', url: 'https://www.eporner.com/api/v2/video/search/?query=asian&per_page=10', referer: 'https://www.eporner.com/' },
  { type: '视频', id: 'mrdouga', name: 'MRDOUGA', url: 'https://mrdouga.com', referer: 'https://mrdouga.com/' },
  {
    type: '视频',
    id: 'ohentai',
    name: 'OHentai',
    url: 'https://ohentai.org',
    headers: { 'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36' },
    referer: 'https://ohentai.org/',
  },
  { type: '视频', id: 'xnxx', name: 'XNXX', url: 'https://www.xnxx.com/best', referer: 'https://www.xnxx.com/' },

  // 漫画源 (11 活跃源；ikmmh 已暂下架)
  { type: '漫画', id: 'baozi', name: '包子漫画', url: 'https://www.twmanga.com/api/bzmhq/amp_comic_list?type=all&region=all&state=all&filter=%2A&page=1&limit=36&language=cn', fallbackUrls: ['https://www.twbzmg.com'], referer: 'https://www.twmanga.com/' },
  {
    type: '漫画',
    id: 'jm',
    name: '禁漫天堂',
    url: 'https://www.cdngwc.net/categories/filter?o=mr&c=0&page=1',
    fallbackUrls: [
      'https://www.cdngwc.club/categories/filter?o=mr&c=0&page=1',
      'https://www.cdngwc.cc/categories/filter?o=mr&c=0&page=1',
      'https://www.cdnbea.net/categories/filter?o=mr&c=0&page=1',
    ],
    headers: jmCfg.headers,
    referer: 'https://www.cdngwc.net/',
    expectedAntiBot: true,
    requiresProtocolSecret: true,
    missingLocalSecret: !jmCfg.hasSecret,
  },
  {
    type: '漫画',
    id: 'picacg',
    name: '哔咔漫画',
    url: 'https://picaapi.picacomic.com/categories',
    headers: picacgCfg.headers,
    referer: 'https://picaapi.picacomic.com/',
    requiresAuthentication: true,
    missingLocalSecret: !picacgCfg.hasApiKey,
  },
  { type: '漫画', id: 'komiic', name: 'Komiic', url: 'https://komiic.com', referer: 'https://komiic.com/' },
  { type: '漫画', id: 'dongman91_comic', name: '91动漫漫画', url: 'https://91dongman.net/manga/tongrenzhi/', referer: 'https://91dongman.net/' },
  {
    type: '漫画',
    id: '8muses',
    name: '8Muses',
    url: 'https://8muses.io/popular',
    headers: { 'User-Agent': 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36' },
    referer: 'https://8muses.io/',
    expectedAntiBot: true,
  },
  { type: '漫画', id: 'gedecomix', name: 'GEDE Comix', url: 'https://gedecomix.com', referer: 'https://gedecomix.com/' },
  {
    type: '漫画',
    id: 'copy',
    name: '拷贝漫画',
    url: 'https://api.mangacopy.com/api/v3/comics?limit=10&platform=3',
    fallbackUrls: ['https://api.2024manga.com/api/v3/comics?limit=10&platform=3'],
    referer: 'https://api.mangacopy.com/',
  },
  { type: '漫画', id: 'jcomic', name: 'JComic', url: 'https://jcomic.net/', headers: { Cookie: 'jcomic_access=verified_user' }, referer: 'https://jcomic.net/' },
  { type: '漫画', id: 'manwa', name: '漫蛙漫画', url: 'https://manwa.me/booklist', referer: 'https://manwa.me/' },
  { type: '漫画', id: 'ehentai', name: 'E-Hentai', url: 'https://e-hentai.org', referer: 'https://e-hentai.org/' },

  // 直播源 (2 — 与客户端 Stripchat + HornyStudents 对齐)
  { type: '直播', id: 'stripchat', name: 'Stripchat', url: 'https://stripchat.com/api/front/v2/models?limit=5&primaryTag=girls', referer: 'https://stripchat.com/' },
  { type: '直播', id: 'hornystudents', name: 'HornyStudents', url: 'https://www.hornystudents.com/', referer: 'https://www.hornystudents.com/' },

  // 论坛源 (2 个主站覆盖 7 个版块)
  { type: '论坛', id: '91forum', name: '91社区自拍区', url: 'https://t924.sol140.com/forumdisplay.php?fid=4', referer: 'https://t924.sol140.com/' },
  { type: '论坛', id: 't66y', name: '草榴社区技术区', url: 'https://t66y.com/thread0806.php?fid=7', referer: 'https://t66y.com/' },
];

const REDIRECT_STATUSES = new Set([301, 302, 303, 307, 308]);
const MAX_REDIRECTS = 3;
const httpsAgent = new https.Agent({ rejectUnauthorized: false });
const httpAgent = new http.Agent();
const CURL_BIN = fs.existsSync('/opt/homebrew/opt/curl/bin/curl') ? '/opt/homebrew/opt/curl/bin/curl' : '/usr/bin/curl';

let cachedProxyUrl;
function detectProxyUrl() {
  if (cachedProxyUrl !== undefined) return cachedProxyUrl;
  const envProxy = process.env.HTTPS_PROXY || process.env.https_proxy || process.env.ALL_PROXY || process.env.all_proxy || process.env.HTTP_PROXY || process.env.http_proxy;
  if (envProxy && envProxy.trim()) {
    cachedProxyUrl = envProxy.trim();
    return cachedProxyUrl;
  }
  if (process.platform === 'darwin') {
    try {
      const out = execFileSync('/usr/sbin/scutil', ['--proxy'], { encoding: 'utf8', timeout: 3000 });
      const getVal = (k) => {
        const m = new RegExp(`^\\s*${k}\\s*:\\s*(.+)$`, 'm').exec(out);
        return m ? m[1].trim() : '';
      };
      if (getVal('HTTPSEnable') === '1' && getVal('HTTPSProxy') && getVal('HTTPSPort')) {
        cachedProxyUrl = `http://${getVal('HTTPSProxy')}:${getVal('HTTPSPort')}`;
        return cachedProxyUrl;
      }
      if (getVal('HTTPEnable') === '1' && getVal('HTTPProxy') && getVal('HTTPPort')) {
        cachedProxyUrl = `http://${getVal('HTTPProxy')}:${getVal('HTTPPort')}`;
        return cachedProxyUrl;
      }
    } catch (_) {
      // Ignore scutil errors
    }
  }
  cachedProxyUrl = null;
  return cachedProxyUrl;
}

function requestViaCurl(targetUrl, source, proxyUrl) {
  return new Promise((resolve) => {
    const reqHeaders = {
      'User-Agent': 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.5 Mobile/15E148 Safari/604.1',
      'Accept': '*/*',
      'Referer': source.referer || `${new URL(targetUrl).origin}/`,
      ...(source.headers || {}),
    };
    const args = ['-sS', '-L', '--max-redirs', String(MAX_REDIRECTS), '-k', '--compressed', '--max-time', '12', '--connect-timeout', '8', '-i', '-w', '\n__AURORA_META__%{http_code}|%{url_effective}|%{size_download}'];
    if (proxyUrl) args.push('-x', proxyUrl);
    for (const [k, v] of Object.entries(reqHeaders)) args.push('-H', `${k}: ${v}`);
    if (source.method === 'POST' && source.body) args.push('-X', 'POST', '--data', source.body);
    args.push(targetUrl);

    execFile(CURL_BIN, args, { timeout: 15000, maxBuffer: 4 * 1024 * 1024, encoding: 'utf8' }, (err, stdout, stderr) => {
      if (err) {
        resolve({ status: 0, bytes: 0, preview: '', headers: {}, finalUrl: targetUrl, redirects: 0, error: (stderr || err.message || 'curl error').trim() });
        return;
      }
      const markerIdx = stdout.lastIndexOf('\n__AURORA_META__');
      const raw = markerIdx >= 0 ? stdout.slice(0, markerIdx) : stdout;
      const meta = markerIdx >= 0 ? stdout.slice(markerIdx + '\n__AURORA_META__'.length).trim() : '';
      const [codeStr, finalUrl, sizeStr] = meta.split('|');
      const splitIdx = raw.lastIndexOf('\r\n\r\n');
      const hdrPart = splitIdx >= 0 ? raw.slice(0, splitIdx) : '';
      const bodyPart = splitIdx >= 0 ? raw.slice(splitIdx + 4) : raw;
      const headers = {};
      for (const line of hdrPart.split(/\r?\n/)) {
        const idx = line.indexOf(':');
        if (idx > 0) headers[line.slice(0, idx).trim().toLowerCase()] = line.slice(idx + 1).trim();
      }
      resolve({
        status: Number(codeStr || 0),
        bytes: Number(sizeStr || bodyPart.length),
        preview: bodyPart.slice(0, 4096).trim(),
        headers,
        finalUrl: finalUrl || targetUrl,
        redirects: 0,
        error: null,
      });
    });
  });
}

function sha256File(filePath) {
  return crypto.createHash('sha256').update(fs.readFileSync(filePath)).digest('hex');
}

function collectFilesRecursive(baseDir, relDir = '') {
  const out = [];
  const full = path.join(baseDir, relDir);
  if (!fs.existsSync(full)) return out;
  for (const name of fs.readdirSync(full).sort()) {
    if (name === '.DS_Store') continue;
    const rel = relDir ? path.join(relDir, name) : name;
    const abs = path.join(baseDir, rel);
    const stat = fs.statSync(abs);
    if (stat.isDirectory()) out.push(...collectFilesRecursive(baseDir, rel));
    else if (stat.isFile()) out.push(rel);
  }
  return out;
}

function runDualPlatformParityCheck() {
  const errors = [];
  const pluginChannels = ['sources', 'metadata', 'reverse-search', 'tag-translations'];
  const androidPluginsRoot = path.join(PROJECT_ROOT, 'app/src/main/assets/plugins');
  const iosPluginsRoot = path.join(PROJECT_ROOT, 'ios/AuroraShelf/Resources/plugins');

  let checkedPluginFiles = 0;
  for (const ch of pluginChannels) {
    const srcFiles = collectFilesRecursive(path.join(PROJECT_ROOT, 'plugins', ch));
    for (const rel of srcFiles) {
      const srcPath = path.join(PROJECT_ROOT, 'plugins', ch, rel);
      const srcHash = sha256File(srcPath);
      const andPath = path.join(androidPluginsRoot, ch, rel);
      const iosPath = path.join(iosPluginsRoot, ch, rel);
      if (!fs.existsSync(andPath)) {
        errors.push(`Android missing plugin asset: ${ch}/${rel}`);
      } else if (sha256File(andPath) !== srcHash) {
        errors.push(`Android SHA-256 drift: ${ch}/${rel}`);
      }
      if (!fs.existsSync(iosPath)) {
        errors.push(`iOS missing plugin resource: ${ch}/${rel}`);
      } else if (sha256File(iosPath) !== srcHash) {
        errors.push(`iOS SHA-256 drift: ${ch}/${rel}`);
      }
      checkedPluginFiles += 1;
    }
  }

  const manifestPath = path.join(PROJECT_ROOT, 'scripts/ota_web/source-manifest.json');
  const manifest = JSON.parse(fs.readFileSync(manifestPath, 'utf8'));
  const androidCorpusPaths = [
    'app/src/main/java/com/aurorashelf/app/data/resilience/SourceHealthRegistry.kt',
    'app/src/main/java/com/aurorashelf/app/model/ContentSource.kt',
    'app/src/main/java/com/aurorashelf/app/model/VideoSources.kt',
    'app/src/main/java/com/aurorashelf/app/data/comic/BaoziComicSource.kt',
    'app/src/main/java/com/aurorashelf/app/data/comic/JmComicSource.kt',
    'app/src/main/java/com/aurorashelf/app/data/comic/JComicSource.kt',
    'app/src/main/java/com/aurorashelf/app/data/comic/ManwaComicSource.kt',
    'app/src/main/java/com/aurorashelf/app/data/FanvideRepository.kt',
    'app/src/main/java/com/aurorashelf/app/data/HuangguoEdgeGateway.kt',
  ];
  const iosCorpusPaths = [
    'ios/AuroraShelf/Services/Resilience/SourceHealthRegistry.swift',
    'ios/AuroraShelf/Data/Video/VideoSourceCatalog.swift',
    'ios/AuroraShelf/Data/Comic/ComicSourceCatalog.swift',
    'ios/AuroraShelf/Data/Forum/ForumSourceCatalog.swift',
    'ios/AuroraShelf/Data/Video/FanvideSourceService.swift',
  ];
  const readCorpus = (relPaths) => relPaths
    .map((p) => path.join(PROJECT_ROOT, p))
    .filter((p) => fs.existsSync(p))
    .map((p) => fs.readFileSync(p, 'utf8'))
    .join('\n');
  const androidCorpus = readCorpus(androidCorpusPaths);
  const iosCorpus = readCorpus(iosCorpusPaths);

  const primaryKeys = ['jm', 'jm-cdn', 'baozi', 't906', 'huangguo', 'huavod', '91dongman', 'jcomic', 'manwa', 'fanvide'];
  for (const key of primaryKeys) {
    const list = manifest.mirrors && manifest.mirrors[key];
    if (!Array.isArray(list) || list.length === 0) continue;
    const primary = list[0];
    const host = new URL(primary).hostname;
    if (!androidCorpus.includes(host)) errors.push(`Android primary mirror drift for ${key}: expected ${host}`);
    if (!iosCorpus.includes(host)) errors.push(`iOS primary mirror drift for ${key}: expected ${host}`);
  }

  console.log(`\n[PARITY] Checked ${checkedPluginFiles} plugin/runtime files (SHA-256) + ${primaryKeys.length} primary mirrors (manifest v${manifest.version})`);
  if (errors.length > 0) {
    for (const e of errors) console.error(`[PARITY FAIL] ${e}`);
    return false;
  }
  console.log(`[PARITY PASS] Android / iOS / plugins / source-manifest.json are 100% aligned.\n`);
  return true;
}

function requestWithRedirects(targetUrl, source, redirectCount = 0) {
  return new Promise((resolve) => {
    let u;
    try {
      u = new URL(targetUrl);
    } catch (err) {
      resolve({ status: 0, bytes: 0, preview: '', finalUrl: targetUrl, redirects: redirectCount, error: `Invalid URL: ${err.message}` });
      return;
    }

    const isHttps = u.protocol === 'https:';
    const client = isHttps ? https : http;
    const method = redirectCount > 0 && source.method === 'POST' ? 'GET' : (source.method || 'GET');

    const reqHeaders = {
      'User-Agent': 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1',
      'Accept': '*/*',
      'Referer': source.referer || `${u.protocol}//${u.host}/`,
      ...(source.headers || {}),
    };

    const req = client.request(
      u,
      {
        method,
        agent: isHttps ? httpsAgent : httpAgent,
        headers: reqHeaders,
        timeout: 12000,
      },
      (res) => {
        const code = res.statusCode || 0;
        const loc = res.headers.location;

        if (REDIRECT_STATUSES.has(code) && loc) {
          res.resume();
          if (redirectCount >= MAX_REDIRECTS) {
            resolve({
              status: code,
              bytes: 0,
              preview: '',
              finalUrl: u.toString(),
              redirects: redirectCount,
              error: `Exceeded max redirects (${MAX_REDIRECTS})`,
            });
            return;
          }
          let nextUrl;
          try {
            nextUrl = new URL(loc, u).toString();
          } catch (err) {
            resolve({
              status: code,
              bytes: 0,
              preview: '',
              finalUrl: u.toString(),
              redirects: redirectCount,
              error: `Invalid redirect Location: ${err.message}`,
            });
            return;
          }
          requestWithRedirects(nextUrl, source, redirectCount + 1).then(resolve);
          return;
        }

        let bytes = 0;
        const chunks = [];
        res.on('data', (c) => {
          bytes += c.length;
          if (chunks.length < 5) chunks.push(c);
        });
        res.on('end', () => {
          const preview = Buffer.concat(chunks).toString('utf8').trim();
          resolve({
            status: code,
            bytes,
            preview,
            finalUrl: u.toString(),
            redirects: redirectCount,
            error: null,
          });
        });
      },
    );

    req.on('timeout', () => {
      req.destroy();
      resolve({
        status: 0,
        bytes: 0,
        preview: '',
        finalUrl: targetUrl,
        redirects: redirectCount,
        error: 'TIMEOUT (12s)',
      });
    });

    req.on('error', (err) => {
      resolve({
        status: 0,
        bytes: 0,
        preview: '',
        finalUrl: targetUrl,
        redirects: redirectCount,
        error: err.message,
      });
    });

    if (method === 'POST' && source.body) {
      req.write(source.body);
    }
    req.end();
  });
}

function classifyOutcome(source, resp) {
  let jsonAppFailure = null;
  if (resp.preview.startsWith('{') || resp.preview.startsWith('[')) {
    try {
      const parsed = JSON.parse(resp.preview);
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed) && parsed.code !== undefined) {
        const codeNum = Number(parsed.code);
        if (Number.isFinite(codeNum) && codeNum !== 200 && codeNum !== 0) {
          jsonAppFailure = `API code=${codeNum}${parsed.errorMsg || parsed.msg || parsed.message ? `: ${parsed.errorMsg || parsed.msg || parsed.message}` : ''}`;
        }
      }
    } catch (_) {
      // Truncated preview chunk; ignore JSON parse failure
    }
  }

  if (resp.status >= 200 && resp.status < 300 && !jsonAppFailure) {
    return { tier: 'PASS', note: resp.redirects > 0 ? `${resp.redirects} redirect(s)` : '', error: null };
  }

  if (source.requiresProtocolSecret && source.missingLocalSecret && jsonAppFailure && /code=401/.test(jsonAppFailure)) {
    return { tier: 'WARN', note: 'reachable, local JM_TOKEN_SECRET not configured', error: jsonAppFailure };
  }

  if (source.requiresAuthentication && [400, 401, 403].includes(resp.status)) {
    const reason = source.missingLocalSecret
      ? 'reachable, local PICACG_API_KEY not configured'
      : 'reachable, user login token required';
    return { tier: 'WARN', note: reason, error: jsonAppFailure };
  }

  const looksLikeWafChallenge =
    (resp.status === 403 || resp.status === 503 || resp.status === 202) &&
    (source.expectedAntiBot ||
      (resp.headers && (resp.headers['cf-mitigated'] === 'challenge' || resp.headers['x-amzn-waf-action'])) ||
      /cloudflare|just a moment|attention required|cf-ray|challenge|ddos-guard/i.test(resp.preview));

  if (looksLikeWafChallenge) {
    return { tier: 'WARN', note: 'reachable, anti-bot/WAF 403 challenge', error: null };
  }

  return {
    tier: 'FAIL',
    note: '',
    error: resp.error || jsonAppFailure || (resp.status ? `Unexpected HTTP ${resp.status}` : 'CONNECT_FAIL'),
  };
}

async function probe(source) {
  const startTime = Date.now();
  const candidates = [source.url, ...(source.fallbackUrls || [])];
  let bestResp = null;
  let bestOutcome = null;

  const proxyUrl = detectProxyUrl();
  for (const candidateUrl of candidates) {
    const reqOpts = {
      ...source,
      referer: `${new URL(candidateUrl).origin}/`,
    };
    let resp = proxyUrl
      ? await requestViaCurl(candidateUrl, reqOpts, proxyUrl)
      : await requestWithRedirects(candidateUrl, reqOpts);
    let outcome = classifyOutcome(source, resp);
    if (outcome.tier === 'FAIL') {
      await new Promise((r) => setTimeout(r, 800));
      resp = proxyUrl
        ? await requestViaCurl(candidateUrl, reqOpts, proxyUrl)
        : await requestWithRedirects(candidateUrl, reqOpts);
      outcome = classifyOutcome(source, resp);
    }
    bestResp = resp;
    bestOutcome = outcome;
    if (outcome.tier === 'PASS' || outcome.tier === 'WARN') {
      break;
    }
  }

  return {
    ...source,
    status: bestResp.status,
    finalUrl: bestResp.finalUrl,
    redirects: bestResp.redirects,
    durationMs: Date.now() - startTime,
    bytes: bestResp.bytes,
    tier: bestOutcome.tier,
    note: bestOutcome.note,
    error: bestOutcome.error,
  };
}

async function main() {
  const parityOk = runDualPlatformParityCheck();
  const proxyUrl = detectProxyUrl();

  console.log(`\n======================================================================`);
  console.log(`开始探测全量 ${sources.length} 个数据源连通性 (proxy=${proxyUrl || 'direct'})`);
  console.log(`======================================================================\n`);

  const results = await Promise.all(sources.map(probe));

  let passed = 0;
  let warned = 0;
  let failed = 0;

  for (const r of results) {
    let icon = 'FAIL';
    if (r.tier === 'PASS') {
      icon = 'PASS';
      passed += 1;
    } else if (r.tier === 'WARN') {
      icon = 'WARN';
      warned += 1;
    } else {
      icon = 'FAIL';
      failed += 1;
    }

    const statusStr = r.status ? `HTTP ${r.status}` : 'CONNECT_FAIL';
    const noteStr = r.note ? ` (${r.note})` : '';
    const errStr = r.error && r.tier === 'FAIL' ? ` [${r.error}]` : '';
    console.log(`[${icon}] [${r.type}] ${r.name.padEnd(14)} -> ${statusStr}${noteStr} | ${r.durationMs}ms | ${r.bytes} bytes${errStr}`);
  }

  console.log(`\n----------------------------------------------------------------------`);
  console.log(`探测汇总: 总计 ${sources.length} | PASS: ${passed} | WARN / RESTRICTED: ${warned} | FAIL: ${failed}`);
  console.log(`----------------------------------------------------------------------\n`);

  if (warned > 0) {
    console.log(`受限 / 需凭据或反爬挑战源 (WARN / RESTRICTED):`);
    for (const w of results.filter((r) => r.tier === 'WARN')) {
      console.log(`- [${w.type}] ${w.name} (${w.id}): HTTP ${w.status} - ${w.note}`);
    }
    console.log('');
  }

  if (failed > 0) {
    console.log(`异常阻断源 (FAIL):`);
    for (const f of results.filter((r) => r.tier === 'FAIL')) {
      console.log(`- [${f.type}] ${f.name} (${f.id}): ${f.finalUrl} -> ${f.error || f.status}`);
    }
    console.log('');
  }

  if (!parityOk || failed > 0) {
    process.exitCode = 1;
  }
}

main().catch((err) => {
  console.error(err);
  process.exitCode = 1;
});
