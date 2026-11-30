import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Firma di release: keystore.properties (NON versionato) o variabili d'ambiente (CI).
// Senza keystore la release resta firmata con la chiave debug, utile solo per il sideload di test.
val ksProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun ksValue(key: String, env: String): String? = ksProps.getProperty(key) ?: System.getenv(env)
val releaseStoreFile = ksValue("storeFile", "PETERCAST_KEYSTORE")

val enableAirPlay = (findProperty("enableAirPlay") as String?)?.toBoolean() ?: true
val opensslDir: String = (findProperty("opensslDir") as String?) ?: System.getenv("OPENSSL_ANDROID_DIR")
    ?: rootProject.file("build/openssl-android").absolutePath

android {
    namespace = "dev.petercast.receiver"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.petercast.receiver"
        // Fire OS 6 (API 25) e successivi. Fire OS 7 = API 28, Fire OS 8 = API 30.
        // NB: i dispositivi Vega OS (Fire TV Stick 4K Select, Stick HD 2026, Stick 4K 3a gen) NON eseguono APK.
        minSdk = 25
        // targetSdk 34 = Fire OS 14 (Android 14). NON portarlo a 37+ senza gestire ACCESS_LOCAL_NETWORK
        // (Android 17: NsdManager e socket LAN bloccati per default). Vedi docs/COMPATIBILITA.md.
        targetSdk = 34
        versionCode = 7
        versionName = "0.5.0-rc2"
        // Distingue sulla TV due compilazioni con lo stesso numero di versione.
        buildConfigField("String", "BUILT_AT", "\"${LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd/MM HH:mm"))}\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        if (enableAirPlay) {
            ndk {
                // Fire TV: armeabi-v7a (la maggior parte degli stick) e arm64-v8a; x86/x86_64 per l'emulatore.
                abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
            }
            externalNativeBuild {
                cmake {
                    arguments += listOf("-DOPENSSL_ANDROID_DIR=$opensslDir", "-DANDROID_STL=none")
                }
            }
        }
    }

    // AirPlay (UxPlay, GPL-3.0) in libpetercast_airplay.so. Prima volta: tools/build_openssl_android.sh
    // Disattivabile con -PenableAirPlay=false (build senza NDK).
    if (enableAirPlay) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
            }
        }
        // Stesso NDK usato per compilare OpenSSL (CI: ANDROID_NDK_LATEST_HOME); la versione va dichiarata uguale.
        (System.getenv("ANDROID_NDK_LATEST_HOME") ?: System.getenv("ANDROID_NDK_HOME"))
            ?.takeIf { file(it).isDirectory }?.let { dir ->
                ndkPath = dir
                file("$dir/source.properties").takeIf { it.isFile }?.readLines()
                    ?.firstOrNull { it.startsWith("Pkg.Revision") }?.substringAfter("=")?.trim()
                    ?.let { ndkVersion = it }
            }
    }

    lint {
        // TV: i controlli Leanback/touchscreen e NewApi devono bloccare la build.
        abortOnError = true
        warningsAsErrors = false
        error.addAll(listOf("NewApi", "MissingLeanbackLauncher", "MissingLeanbackSupport", "ImpliedTouchscreenHardware",
            "PermissionImpliesUnsupportedHardware", "MissingTvBanner", "InlinedApi"))
        // targetSdk 34 voluto (vedi docs/COMPATIBILITA.md): non è un difetto da segnalare a ogni build.
        disable.add("OldTargetApi")
        xmlReport = true
        htmlReport = true
    }

    buildFeatures {
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = file(releaseStoreFile)
                storePassword = ksValue("storePassword", "PETERCAST_KEYSTORE_PASSWORD")
                keyAlias = ksValue("keyAlias", "PETERCAST_KEY_ALIAS")
                keyPassword = ksValue("keyPassword", "PETERCAST_KEY_PASSWORD")
                enableV1Signing = true   // Fire OS 6/7 legacy
                enableV2Signing = true   // obbligatoria su Fire OS 8+
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (releaseStoreFile != null) signingConfigs.getByName("release")
                else signingConfigs.getByName("debug")
            vcsInfo.include = false // non incorporare la revisione git nell'APK
        }
    }

    packaging {
        resources.excludes += listOf("kotlin-tooling-metadata.json", "DebugProbesKt.bin", "META-INF/*.version")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

// PeterCast Sender incluso negli asset del ricevitore: il telefono lo scarica dalla TV inquadrando
// il QR code (SenderDownloadServer). Disattivabile per la build destinata all'Amazon Appstore:
//   ./gradlew :app:assembleRelease -PembedSender=false
val embedSender = (findProperty("embedSender") as String?)?.toBoolean() ?: true
val senderAssetsDir = layout.buildDirectory.dir("generated/senderAssets")
val copySenderApk = tasks.register<Copy>("copySenderApk") {
    dependsOn(":sender:assembleRelease")
    from(rootProject.file("sender/build/outputs/apk/release")) {
        include("*.apk")
        rename { "sender.apk" }
    }
    into(senderAssetsDir)
}
if (embedSender) {
    android.sourceSets.getByName("main").assets.srcDir(senderAssetsDir)
    tasks.matching { t ->
        t.name != "copySenderApk" && (t.name.contains("Assets") || t.name.contains("lint", ignoreCase = true))
    }.configureEach { dependsOn(copySenderApk) }
}

// Runtime: nessuna dipendenza esterna (solo framework Android + Kotlin stdlib).
// Niente SDK pubblicitari, analytics, telemetria o Google Play Services.
// Le dipendenze qui sotto sono SOLO per i test e non finiscono nell'APK.
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303") // org.json reale per i test JVM (android.jar ha solo stub)

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
