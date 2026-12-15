plugins {
 id("com.android.application")
 id("org.jetbrains.kotlin.android")
 id("com.google.devtools.ksp")
 id("org.jetbrains.kotlin.plugin.compose")
}
android {
 namespace = "cn.anran.aiassistant.direct"
 compileSdk = 35
 defaultConfig { applicationId = "cn.anran.aiassistant.direct.cloudtest"; minSdk = 26; targetSdk = 35; versionCode = rootProject.file("VERSION_CODE").readText().trim().toInt(); versionName = rootProject.file("VERSION").readText().trim() }
 buildTypes.all { buildConfigField("boolean","BUNDLED_CLOUD_TEST","false") }
 buildFeatures { compose = true; buildConfig = true }
 androidResources { ignoreAssetsPattern += ":voice-short-review:speaker-overlap:local-wake-word:experience-preview.json:cloudtest-*" }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget = "17" }
 lint { abortOnError = true; checkReleaseBuilds = true }
 packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}
dependencies {
 implementation("androidx.core:core-ktx:1.15.0")
 implementation(files("libs/zip4j-2.11.6.jar"))
 implementation(files("libs/android-vad-webrtc-2.0.10.aar"))
 implementation(files("libs/sherpa-onnx-2.0.2.aar"))
 implementation(files("libs/onnxruntime-java-bridge-1.28.2.aar"))
 implementation("com.squareup.okhttp3:okhttp:4.12.0")
 implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
 implementation("androidx.activity:activity-compose:1.10.0")
 implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
 implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
 implementation(platform("androidx.compose:compose-bom:2024.12.01"))
 implementation("androidx.compose.ui:ui")
 implementation("androidx.compose.foundation:foundation")
 implementation("androidx.compose.material3:material3")
 implementation("androidx.compose.material:material-icons-extended")
 implementation("androidx.room:room-runtime:2.6.1")
 implementation("androidx.room:room-ktx:2.6.1")
 implementation("androidx.work:work-runtime-ktx:2.10.0")
 ksp("androidx.room:room-compiler:2.6.1")
}

ksp { arg("room.schemaLocation", "$projectDir/schemas") }
