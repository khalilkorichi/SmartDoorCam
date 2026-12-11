import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

val localProps = Properties().apply {
  val f = rootProject.file("local.properties")
  if (f.exists()) f.inputStream().use { load(it) }
}
val rawUpdateRepo = localProps.getProperty("github.update.repo", "khalilkorichi/SmartDoorCam").trim()
val safeUpdateRepo = if (
  Regex("^[A-Za-z0-9][A-Za-z0-9_.-]*/[A-Za-z0-9][A-Za-z0-9_.-]*$").matches(rawUpdateRepo) &&
  !rawUpdateRepo.contains("..")
) {
  rawUpdateRepo
} else {
  "khalilkorichi/SmartDoorCam"
}

val hasGoogleServicesConfig = file("google-services.json").exists()

android {
  namespace = "com.example.smartdoorcam"
  compileSdk {
    version = release(37) {
      minorApiLevel = 1
    }
  }
  defaultConfig {
    applicationId = "com.example.smartdoorcam"
    minSdk = 26
    targetSdk = 36
    versionCode = 57
    versionName = "3.39.6"
    // Public GitHub Releases endpoint only — ZERO GitHub tokens or secrets in BuildConfig!
    buildConfigField("String", "GITHUB_UPDATE_REPO", "\"$safeUpdateRepo\"")
    buildConfigField("String", "GITHUB_REPO_URL", "\"https://github.com/$safeUpdateRepo\"")
    buildConfigField("String", "GITHUB_LATEST_RELEASE_API", "\"https://api.github.com/repos/$safeUpdateRepo/releases/latest\"")
    buildConfigField("boolean", "FCM_CONFIGURED", hasGoogleServicesConfig.toString())
    // ZERO hardcoded secrets or credentials in BuildConfig!
    // All Tuya secrets and API tokens are entered at runtime or imported via PIN-encrypted SDC2 bundles
    // and sealed exclusively inside hardware-backed Android Keystore (AES-256-GCM).
  }

  splits {
    abi {
      isEnable = true
      reset()
      // Dedicated per-ABI APKs strip ~52+ MB of unused ONNX native binaries per install
      include("arm64-v8a", "armeabi-v7a", "x86_64")
      isUniversalApk = false
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  buildFeatures {
    compose = true
    buildConfig = true
    aidl = false
    shaders = false
  }
  packaging {
    resources {
      excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
  }
}

dependencies {
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.work.runtime.ktx)
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  implementation(libs.onnxruntime.android)
  implementation(libs.stream.webrtc.android)
  // Firebase Cloud Messaging ONLY (Zero-Knowledge Data-Only Wake) — NEVER add analytics/crashlytics/storage/firestore!
  implementation(libs.firebase.messaging)
  testImplementation("junit:junit:4.13.2")
}

// Conditional Google Services plugin: builds & tests cleanly both WITH and WITHOUT app/google-services.json!
if (hasGoogleServicesConfig) {
  apply(plugin = "com.google.gms.google-services")
}
