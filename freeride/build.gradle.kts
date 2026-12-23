plugins { id("com.android.application") }

android {
    namespace = "inc.fun.joyride"
    compileSdk = 37
    dependenciesInfo { includeInApk = false }
    buildFeatures { buildConfig = true }
    defaultConfig {
        applicationId = "inc.fun.joyride.free"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        minSdk = 30
        targetSdk = 37
        versionCode = 9
        versionName = "0.4.1"
        ndk { abiFilters += "arm64-v8a" }
    }
    sourceSets.named("main") {
        java.directories.add("build/generated/joyrideArt")
        assets.directories.add("../app/src/main/assets/licenses")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            if (providers.gradleProperty("uiPreview").isPresent) {
                applicationIdSuffix = ".preview"
            }
        }
        release {
            isMinifyEnabled = false
        }
    }
}

dependencies {
    implementation("androidx.activity:activity:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.javascriptengine:javascriptengine:1.1.1")
    implementation(files("libs/sherpa-onnx-2.0.4-arm64.aar"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}

// Share the original OpenGL renderer without importing the ChatGPT account screens.
val syncJoyrideArt = tasks.register<Sync>("syncJoyrideArt") {
    from("../app/src/main/java") { include("inc/fun/joyride/art/*.java") }
    into(layout.buildDirectory.dir("generated/joyrideArt"))
}
tasks.named("preBuild") { dependsOn(syncJoyrideArt) }
