import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val sourceSecrets = Properties().apply {
    rootProject.file("source-secrets.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}

fun sourceSecret(name: String): String =
    providers.environmentVariable(name).orNull ?: sourceSecrets.getProperty(name).orEmpty()

fun String.asBuildConfigString(): String = "\"${replace("\\", "\\\\").replace("\"", "\\\"")}\""

android {
    namespace = "com.aurorashelf.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.aurorashelf.app"
        minSdk = 26
        targetSdk = 37
        versionCode = 290
        versionName = "2.22.3"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        buildConfigField("String", "AUTH_API_BASE_URL", "\"https://bananarey.us/auth-api\"")

        buildConfigField("String", "PICACG_API_KEY", sourceSecret("PICACG_API_KEY").asBuildConfigString())
        buildConfigField(
            "String",
            "PICACG_SIGNATURE_SECRET",
            sourceSecret("PICACG_SIGNATURE_SECRET").asBuildConfigString(),
        )
        buildConfigField("String", "JM_TOKEN_SECRET", sourceSecret("JM_TOKEN_SECRET").asBuildConfigString())
        buildConfigField("String", "JM_TOKEN_SECRET_2", sourceSecret("JM_TOKEN_SECRET_2").asBuildConfigString())
        buildConfigField("String", "JM_DATA_SECRET", sourceSecret("JM_DATA_SECRET").asBuildConfigString())

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
    }

    signingConfigs {
        create("release") {
            val allowDebugFallbackForCi = providers.gradleProperty("allowDebugFallbackForCi").orNull?.toBoolean() == true
            val isReleaseTaskRequested = gradle.startParameter.taskNames.any { taskName ->
                taskName.contains("Release", ignoreCase = true)
            }
            val storePath = providers.environmentVariable("AURORA_KEYSTORE_PATH").orNull
                ?: sourceSecrets.getProperty("AURORA_KEYSTORE_PATH")
            val resolvedStoreFile = storePath?.takeIf { it.isNotBlank() }?.let { raw ->
                val candidate = File(raw)
                if (candidate.isAbsolute) candidate else rootProject.file(raw)
            }
            if (resolvedStoreFile != null && resolvedStoreFile.isFile) {
                storeFile = resolvedStoreFile
                storePassword = providers.environmentVariable("AURORA_KEYSTORE_PASSWORD").orNull
                    ?: sourceSecrets.getProperty("AURORA_KEYSTORE_PASSWORD")
                keyAlias = providers.environmentVariable("AURORA_KEY_ALIAS").orNull
                    ?: sourceSecrets.getProperty("AURORA_KEY_ALIAS")
                keyPassword = providers.environmentVariable("AURORA_KEY_PASSWORD").orNull
                    ?: sourceSecrets.getProperty("AURORA_KEY_PASSWORD")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            } else if (isReleaseTaskRequested && !allowDebugFallbackForCi) {
                throw GradleException(
                    "Formal Android Release keystore is required for Release builds, " +
                        "but AURORA_KEYSTORE_PATH is missing or does not exist (${resolvedStoreFile?.path ?: "unset"}).",
                )
            } else {
                val debugCfg = getByName("debug")
                storeFile = debugCfg.storeFile
                storePassword = debugCfg.storePassword
                keyAlias = debugCfg.keyAlias
                keyPassword = debugCfg.keyPassword
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        jniLibs {
            useLegacyPackaging = false
        }
    }

    testOptions {
        animationsDisabled = true
        unitTests {
            isReturnDefaultValues = true
        }
    }

    lint {
        disable += "ModifierParameter"
    }
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

val syncBundledPlugins = tasks.register<Sync>("syncBundledPlugins") {
    from(rootProject.file("plugins")) {
        include("contract.json", "sources/**", "metadata/**", "reverse-search/**", "tag-translations/**")
    }
    into(layout.projectDirectory.dir("src/main/assets/plugins"))
}

tasks.named("preBuild").configure {
    dependsOn(syncBundledPlugins)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")

    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.core:core-splashscreen:1.2.0")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    // 100% Native Google Material 3 Expressive 1.5.0 GA (MotionScheme, MaterialExpressiveTheme,
    // ShortNavigationBar, WideNavigationRail, LoadingIndicator, WavyProgressIndicator,
    // FloatingToolbar, ButtonGroup / ToggleButton) + Adaptive WindowSizeClass
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.compose.material3.adaptive:adaptive:1.3.0")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("io.coil-kt.coil3:coil-compose:3.6.3")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.6.3")
    implementation("org.jsoup:jsoup:1.24.1")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    implementation("androidx.media3:media3-database:1.11.1")
    implementation("androidx.media3:media3-datasource:1.11.1")
    implementation(group = "com.github.InfinityLoop1308.PipePipeExtractor", name = "extractor")
    implementation("net.java.dev.jna:jna:5.16.0@aar")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
}
