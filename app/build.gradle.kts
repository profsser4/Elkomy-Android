plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("com.google.gms.google-services") }
android {
    namespace = "com.elkomy.app"
    compileSdk = 34
    buildFeatures { buildConfig = true }
    signingConfigs { getByName("debug") {
        storeFile = file("debug.keystore"); storePassword = "android"; keyAlias = "androiddebugkey"; keyPassword = "android" } }
    defaultConfig {
        applicationId = "com.elkomy.app"; minSdk = 24; targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt(); versionName = "1.0"
        val srv = file("../server_url.txt").takeIf { it.exists() }?.readText()?.trim() ?: ""
        buildConfigField("String", "SERVER_URL", "\"$srv\"")
        val repo = file("../repo.txt").takeIf { it.exists() }?.readText()?.trim() ?: "CHANGE-ME/CHANGE-ME"
        buildConfigField("String", "REPO", "\"$repo\"")
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    // لازم لمحرك yt-dlp: ملفات بايثون وffmpeg لازم تتفك على الجهاز عشان تتشغّل
    packaging { jniLibs { useLegacyPackaging = true } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17"; freeCompilerArgs += "-Xskip-metadata-version-check" }
}
dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.videolan.android:libvlc-all:3.6.0")
    implementation(platform("com.google.firebase:firebase-bom:33.1.2"))
    implementation("com.google.firebase:firebase-messaging")
    // محرك yt-dlp (تحميل من +1000 موقع) + FFmpeg لدمج الصوت والصورة
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
}
