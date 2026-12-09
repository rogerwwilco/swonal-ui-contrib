import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipInputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

fun readRepoVersion(versionFile: File): String? {
    if (!versionFile.isFile) return null
    for (rawLine in versionFile.readLines()) {
        val line = rawLine.substringBefore('#').trim()
        if (line.isEmpty()) continue
        val value = if ('=' in line) line.substringAfter('=').trim() else line
        if (value.isNotEmpty()) return value
    }
    return null
}

fun deriveVersionCode(versionName: String): Int {
    val core = versionName.substringBefore('-').substringBefore('+').trim()
    val parts = core.split('.')
    if (parts.size < 3) {
        throw GradleException(
            "Cannot derive Android versionCode from versionName '$versionName': expected MAJOR.MINOR.PATCH"
        )
    }
    val major = parts[0].toIntOrNull()
    val minor = parts[1].toIntOrNull()
    val patch = parts[2].toIntOrNull()
    if (major == null || minor == null || patch == null || major < 0 || minor < 0 || patch < 0) {
        throw GradleException("Invalid numeric components in versionName '$versionName'")
    }
    if (minor >= 100 || patch >= 100) {
        throw GradleException(
            "Cannot derive Android versionCode from versionName '$versionName': minor ($minor) and patch ($patch) must both be < 100"
        )
    }
    return major * 10000 + minor * 100 + patch
}

android {
    namespace = "com.swonal.kiosk"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.swonal.kiosk"
        minSdk = 23
        targetSdk = 34
        val repoVersionName = readRepoVersion(rootProject.file("../../version.properties"))
        val propVersionName = (project.findProperty("swonalVersionName") as String?)?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedVersionName = propVersionName ?: repoVersionName ?: "2.21.0"
        val propVersionCode = (project.findProperty("swonalVersionCode") as String?)?.toIntOrNull()
        versionName = resolvedVersionName
        versionCode = propVersionCode ?: deriveVersionCode(resolvedVersionName)
        val bugWebhook = (project.findProperty("swonalBugReportWebhook") as String?)?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: System.getenv("SWONAL_BUG_REPORT_WEBHOOK")?.trim().orEmpty()
        val escapedBugWebhook = bugWebhook.replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "BUG_REPORT_WEBHOOK_URL", "\"$escapedBugWebhook\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        val ksPath = System.getenv("SWONAL_KEYSTORE_PATH")
        if (!ksPath.isNullOrBlank()) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = System.getenv("SWONAL_KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("SWONAL_KEY_ALIAS") ?: "swonal"
                keyPassword = System.getenv("SWONAL_KEY_PASSWORD") ?: ""
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val requireReleaseSigning =
                (project.findProperty("swonalRequireReleaseSigning") as String?)?.toBoolean() == true
            val releaseSigningConfig = signingConfigs.findByName("release")
            if (requireReleaseSigning && releaseSigningConfig == null) {
                throw GradleException(
                    "Release signing is required (-PswonalRequireReleaseSigning=true) but no release keystore is configured. " +
                        "Set SWONAL_KEYSTORE_PATH (and SWONAL_KEYSTORE_PASSWORD, SWONAL_KEY_ALIAS, SWONAL_KEY_PASSWORD)."
                )
            }
            signingConfig = releaseSigningConfig ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    lint {
        error += "NewApi"
        // Work around exponential recursion hang in androidx.fragment:fragment:1.8.5
        // UnsafeFragmentLifecycleObserverDetector.RecursiveMethodVisitor on large Fragments.
        disable += setOf(
            "FragmentLiveDataObserve",
            "FragmentBackPressedCallback",
            "FragmentAddMenuProvider",
            // Pre-existing non-API-23 issues: GeckoView transitive NotificationUtil (Android 13+),
            // StockOverlayService foregroundServiceType (Android 14+, kiosk runs API 23), and
            // obtainStyledAttributes(intArrayOf(...)) literal index in RoutineBuilderDialog.
            "NotificationPermission",
            "ForegroundServiceType",
            "ResourceType"
        )
        abortOnError = true
        checkReleaseBuilds = false
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.google.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)

    // Embedded modern WebView engine (Mozilla GeckoView 140 ESR for arm64-v8a, minSdk 21+)
    // Replaces Android 6.0's obsolete System WebView v44 so /history, /settings, /admin render 100% in-app.
    implementation(libs.geckoview.arm64)

    // Networking & Serialization
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    // Media & Images (API 23 compatible)
    implementation(libs.coil)
    implementation(libs.coil.svg)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)

    // Native QR Code generation
    implementation(libs.zxing.core)

    // Bundled Modern SQLite (SQLite 3.46+ for API 23 compatibility & UPSERT/WAL/VACUUM INTO)
    implementation(libs.androidx.sqlite)
    implementation(libs.androidx.sqlite.bundled)

    // Embedded lightweight HTTP & WebSocket server for serverless LAN Companion & local web views
    implementation(libs.nanohttpd)
    implementation(libs.nanohttpd.websocket)

    // Offline on-device Speech-to-Text (Vosk over AudioRecord — zero Google Services required)
    implementation(libs.jna) {
        artifact { type = "aar" }
    }
    implementation(libs.vosk.android)

    // Pure-Java X.509 certificate generator for optional on-device HTTPS (:53443)
    implementation(libs.bouncycastle.bcpkix)

    // BZip2 decompression for BSDIFF40 incremental APK delta updates (desugared for API 23)
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    implementation(libs.commons.compress)

    // Unit Tests (JUnit 5 + MockWebServer + Host JVM Bundled SQLite)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.sqlite.bundled.jvm)
}

configurations.matching { it.name.contains("UnitTest") }.configureEach {
    exclude(group = "androidx.sqlite", module = "sqlite-bundled-android")
}

val syncWebAssets by tasks.registering {
    val distClientDir = file("../../server-app/dist/client")
    val webAssetsDir = file("src/main/assets/web")
    inputs.files(fileTree(distClientDir))
    outputs.dir(webAssetsDir)
    doLast {
        val builtIndex = file("../../server-app/dist/client/index.html")
        if (builtIndex.exists()) {
            webAssetsDir.deleteRecursively()
            distClientDir.copyRecursively(webAssetsDir, overwrite = true)
        } else if (!file("${webAssetsDir.path}/index.html").exists()) {
            logger.warn("syncWebAssets: packages/server-app/dist/client/index.html not found; writing fallback stub index.html. Run `npm run build` in packages/server-app first for full web SPA.")
            webAssetsDir.mkdirs()
            file("${webAssetsDir.path}/index.html").writeText(
                """<!DOCTYPE html><html><head><meta charset="utf-8"><title>Swonal</title></head><body style="background:#0A0D14;color:#E2E8F0;font-family:sans-serif;padding:24px;"><h2>Swonal Embedded Server</h2><p>Web SPA assets have not been built yet. Run <code>npm run build</code> in <code>packages/server-app</code>.</p></body></html>"""
            )
        }
    }
}

// Built-in exercise catalog shared with server-app: packages/catalog/exercises.json ->
// assets/catalog/exercises.json. Generated under build/ (never committed), so there is one copy in git.
val catalogAssetsDir = layout.buildDirectory.dir("generated/catalogAssets")
val syncCatalogAssets by tasks.registering {
    // exercises.json (the catalog) and legacy-seed.json (values older seeds wrote, for the reconcile).
    val catalogFiles = listOf("exercises.json", "legacy-seed.json").map { file("../../catalog/$it") }
    inputs.files(catalogFiles) // a missing file fails the build here
    outputs.dir(catalogAssetsDir)
    doLast {
        for (src in catalogFiles) {
            val dest = catalogAssetsDir.get().file("catalog/${src.name}").asFile
            dest.parentFile.mkdirs()
            src.copyTo(dest, overwrite = true)
        }
    }
}
android.sourceSets.getByName("main").assets.srcDir(catalogAssetsDir)

val syncVoskModel by tasks.registering {
    val modelName = "vosk-model-small-en-us-0.15"
    val modelUrl = "https://alphacephei.com/vosk/models/$modelName.zip"
    val expectedSha256 = "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498"
    val modelAssetsDir = file("src/main/assets/$modelName")
    val manifestFile = file("${modelAssetsDir.path}/asset-manifest.txt")
    val cacheDir = System.getenv("SWONAL_VOSK_CACHE_DIR")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { File(it) }
        ?: file("${layout.buildDirectory.get().asFile}/tmp")
    outputs.dir(modelAssetsDir)
    onlyIf { !file("${modelAssetsDir.path}/am/final.mdl").exists() || !manifestFile.exists() }
    doLast {
        fun sha256Hex(target: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            target.inputStream().buffered().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        val cachedZip = File(cacheDir, "$modelName.zip")
        cachedZip.parentFile?.mkdirs()
        if (!cachedZip.exists() || cachedZip.length() < 10_000_000L) {
            logger.lifecycle("syncVoskModel: Downloading $modelUrl ...")
            val tempDownload = File(cacheDir, "$modelName.zip.part")
            try {
                URI(modelUrl).toURL().openStream().use { input ->
                    tempDownload.outputStream().use { output -> input.copyTo(output) }
                }
                if (cachedZip.exists()) cachedZip.delete()
                if (!tempDownload.renameTo(cachedZip)) {
                    tempDownload.copyTo(cachedZip, overwrite = true)
                    tempDownload.delete()
                }
            } catch (e: Exception) {
                tempDownload.delete()
                throw e
            }
        }
        val actualSha256 = sha256Hex(cachedZip)
        if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
            cachedZip.delete()
            throw GradleException(
                "syncVoskModel: SHA-256 mismatch for ${cachedZip.path}. " +
                    "Expected $expectedSha256, got $actualSha256. Corrupted archive deleted."
            )
        }
        modelAssetsDir.deleteRecursively()
        modelAssetsDir.mkdirs()
        val relPaths = mutableListOf<String>()
        ZipInputStream(cachedZip.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val stripped = entry.name.removePrefix("$modelName/").trimStart('/')
                if (stripped.isNotEmpty() && !stripped.contains("..")) {
                    val outFile = File(modelAssetsDir, stripped)
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        outFile.outputStream().use { fos -> zis.copyTo(fos) }
                        relPaths += stripped
                    }
                }
                zis.closeEntry()
            }
        }
        manifestFile.writeText(relPaths.sorted().joinToString("\n") + "\n")
        logger.lifecycle("syncVoskModel: Bundled ${relPaths.size} files into ${modelAssetsDir.path} (SHA-256 verified)")
    }
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(syncWebAssets, syncCatalogAssets, syncVoskModel)
}
