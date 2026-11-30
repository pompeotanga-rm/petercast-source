import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ksProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun ksValue(key: String, env: String): String? = ksProps.getProperty(key) ?: System.getenv(env)
val releaseStoreFile = ksValue("storeFile", "PETERCAST_KEYSTORE")

android {
    namespace = "dev.petercast.sender"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.petercast.sender"
        // API 29: AudioPlaybackCapture, KEY_PREPEND_HEADER_TO_SYNC_FRAMES, FGS mediaProjection.
        // Fire tablet Fire OS 8 = API 30; Pixel e smartphone Android 10+.
        minSdk = 29
        targetSdk = 34
        versionCode = 6
        versionName = "0.4.0-rc2"
    }

    buildFeatures { buildConfig = true }

    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = file(releaseStoreFile)
                storePassword = ksValue("storePassword", "PETERCAST_KEYSTORE_PASSWORD")
                keyAlias = ksValue("keyAlias", "PETERCAST_KEY_ALIAS")
                keyPassword = ksValue("keyPassword", "PETERCAST_KEY_PASSWORD")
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
            vcsInfo.include = false
        }
    }

    lint {
        abortOnError = true
        error.addAll(listOf("NewApi", "InlinedApi"))
        disable.add("OldTargetApi")
        xmlReport = true
    }

    testOptions { unitTests.isReturnDefaultValues = true }

    packaging {
        resources.excludes += listOf("kotlin-tooling-metadata.json", "DebugProbesKt.bin", "META-INF/*.version")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

// Build "completa": include l'APK della TV per installarla/aggiornarla dal telefono (Installa su Fire TV).
//   ./gradlew :sender:assembleRelease -PembedReceiver=/percorso/app-release.apk
// Senza la proprieta' si ottiene il sender "leggero" (quello incluso nella TV e scaricabile dal QR).
val embedReceiver = findProperty("embedReceiver") as String?
val receiverAssetsDir = layout.buildDirectory.dir("generated/receiverAssets")
val copyReceiverApk = tasks.register<Copy>("copyReceiverApk") {
    val src = embedReceiver
    if (src != null) from(file(src)) { rename { "receiver.apk" } }
    into(receiverAssetsDir)
    doFirst { receiverAssetsDir.get().asFile.deleteRecursively() }
}
android.sourceSets.getByName("main").assets.srcDir(receiverAssetsDir)
android.androidResources.noCompress += "apk"
tasks.matching { t ->
    t.name != "copyReceiverApk" && (t.name.contains("Assets") || t.name.contains("lint", ignoreCase = true))
}.configureEach { dependsOn(copyReceiverApk) }

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
