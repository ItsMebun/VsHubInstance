plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
}

android {
  namespace = "com.example"
  compileSdk = 36

  defaultConfig {
    applicationId = providers.gradleProperty("APPLICATION_ID").getOrElse("com.example.vscodium")
    minSdk = 29
    targetSdk = 34
    versionCode = 1
    versionName = "1.0"

    ndk {
      abiFilters += listOf("arm64-v8a")
    }

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  packaging {
    jniLibs {
      useLegacyPackaging = true
      // Preserve pre-patched glibc/Termux ELF layouts from NDK llvm-strip in CI builds.
      keepDebugSymbols += "**/*.so"
    }
    resources {
      excludes += listOf("win/**", "darwin/**", "linux/**", "freebsd/**", "aix/**")
    }
  }

  sourceSets {
    getByName("main") {
      assets.srcDirs("src/main/assets")
      jniLibs.srcDirs("src/main/jniLibs")
    }
  }

  androidResources {
    noCompress += listOf("zst", "gz", "tgz")
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions {
    unitTests {
      isIncludeAndroidResources = true
    }
  }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.activity.compose)
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.webkit)
  implementation(libs.commons.compress)
  implementation(libs.zstd.jni)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)

  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
}

// Ensure server assets and manifest are fetched and staged before Android asset generation
val stageServerAssets = tasks.register<Exec>("stageServerAssets") {
  description = "Ensures VSCodium server archive and manifest are fetched and staged into assets"
  group = "build"
  workingDir = rootDir
  commandLine = listOf("bash", "${rootDir}/scripts/fetch-server.sh")
}

val stageToolsAssets = tasks.register<Exec>("stageToolsAssets") {
  description = "Ensures native terminal binaries and support archive are fetched and staged"
  group = "build"
  workingDir = rootDir
  mustRunAfter(stageServerAssets)
  commandLine = listOf("bash", "${rootDir}/scripts/fetch-tools.sh")
}

tasks.named("preBuild") {
  dependsOn(stageServerAssets, stageToolsAssets)
}

tasks.withType<Test> {
    maxHeapSize = "2g"
}

val appVersionNameForApk = android.defaultConfig.versionName ?: "1.0"
val apkOutputsDir = layout.buildDirectory.dir("outputs/apk")

val stageNamedDebugApk = tasks.register("stageNamedDebugApk") {
  description = "Copies debug APK to vscodium-android-v<version>-debug.apk"
  group = "build"
  val version = appVersionNameForApk
  val baseDir = apkOutputsDir
  doLast {
    val debugDir = baseDir.get().dir("debug").asFile
    val src = File(debugDir, "app-debug.apk")
    if (src.exists()) {
      src.copyTo(File(debugDir, "vscodium-android-v${version}-debug.apk"), overwrite = true)
    }
  }
}

val stageNamedReleaseApk = tasks.register("stageNamedReleaseApk") {
  description = "Copies release APK to vscodium-android-v<version>.apk"
  group = "build"
  val version = appVersionNameForApk
  val baseDir = apkOutputsDir
  doLast {
    val releaseDir = baseDir.get().dir("release").asFile
    val signed = File(releaseDir, "app-release.apk")
    val unsigned = File(releaseDir, "app-release-unsigned.apk")
    val src = when {
      signed.exists() -> signed
      unsigned.exists() -> unsigned
      else -> null
    }
    if (src != null) {
      val suffix = if (src.name.contains("unsigned")) "-unsigned" else ""
      src.copyTo(File(releaseDir, "vscodium-android-v${version}${suffix}.apk"), overwrite = true)
    }
  }
}

tasks.matching { it.name == "assembleDebug" }.configureEach {
  finalizedBy(stageNamedDebugApk)
}

tasks.matching { it.name == "assembleRelease" }.configureEach {
  finalizedBy(stageNamedReleaseApk)
}

