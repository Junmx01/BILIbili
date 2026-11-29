import java.util.Properties
plugins { id("com.android.application"); id("org.jetbrains.kotlin.plugin.compose") }
val appVersion = Properties().apply { rootProject.file("version.properties").inputStream().use(::load) }
val ownSigning = listOf("BILIPLAY_STORE_FILE", "BILIPLAY_STORE_PASSWORD", "BILIPLAY_KEY_ALIAS", "BILIPLAY_KEY_PASSWORD")
    .associateWith { providers.gradleProperty(it).orNull }
val ownSigningReady = ownSigning.values.all { !it.isNullOrBlank() } && file(ownSigning.getValue("BILIPLAY_STORE_FILE")!!).isFile
android {
    namespace = "io.github.sodarx.biliplay"
    compileSdk = 37
    defaultConfig {
        applicationId = "io.github.junmx01.biliplay"
        minSdk = 29
        targetSdk = 37
        versionCode = appVersion.getProperty("versionCode").toInt()
        versionName = appVersion.getProperty("versionName")
    }
    // Personal fork: one variant, signed with our own key for both debug and release, so every
    // build installs over the previous one and keeps the data. The key lives outside the repo:
    // put BILIPLAY_STORE_FILE / _STORE_PASSWORD / _KEY_ALIAS / _KEY_PASSWORD in
    // ~/.gradle/gradle.properties (see docs/SIGNING.md).
    if (ownSigningReady) {
        signingConfigs.create("own") {
            storeFile = file(ownSigning.getValue("BILIPLAY_STORE_FILE")!!)
            storePassword = ownSigning["BILIPLAY_STORE_PASSWORD"]
            keyAlias = ownSigning["BILIPLAY_KEY_ALIAS"]
            keyPassword = ownSigning["BILIPLAY_KEY_PASSWORD"]
        }
    }
    buildTypes {
        debug { if (ownSigningReady) signingConfig = signingConfigs.getByName("own") }
        release {
            isMinifyEnabled = true; isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (ownSigningReady) signingConfig = signingConfigs.getByName("own")
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    lint { abortOnError = true; checkReleaseBuilds = true; fatal.add("UnusedResources"); fatal.add("UnusedIds") }
}
abstract class VerifyOwnSigning : DefaultTask() {
    @get:Input abstract val ready: Property<Boolean>
    @TaskAction fun verify() {
        check(ready.get()) {
            "没有找到自己的签名：请在 ~/.gradle/gradle.properties 里填好 BILIPLAY_STORE_FILE 等四项（见 docs/SIGNING.md）。" +
                "不要用别的签名安装，否则会覆盖不了手机上的旧版。"
        }
    }
}
val verifyOwnSigning = tasks.register<VerifyOwnSigning>("verifyOwnSigning") { ready.set(ownSigningReady) }
tasks.configureEach {
    if (name.matches(Regex("(package|bundle)(Debug|Release)"))) dependsOn(verifyOwnSigning)
}
dependencies {
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation(project(":core"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui:1.12.1")
    implementation("androidx.compose.foundation:foundation:1.12.1")
    implementation("androidx.compose.material3:material3:1.5.0-rc01")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-session:1.11.1")
    implementation("io.coil-kt.coil3:coil-compose:3.3.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.3.0")
}
