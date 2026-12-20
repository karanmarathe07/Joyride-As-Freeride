import java.util.Properties

plugins { id("com.android.application") }

android {
    namespace = "inc.fun.joyride"
    compileSdk = 37
    dependenciesInfo { includeInApk = false }
    buildFeatures { buildConfig = true }
    defaultConfig {
        applicationId = "inc.fun.joyride.free"
        minSdk = 30
        targetSdk = 37
        versionCode = 2
        versionName = "0.2.0"
        ndk { abiFilters += "arm64-v8a" }
        // Optional Picovoice AccessKey for the wake word. The app settings can also hold it.
        val local = Properties().also { props ->
            val file = rootProject.file("local.properties")
            if (file.isFile) file.inputStream().use(props::load)
        }
        val accessKey = System.getenv("PICOVOICE_ACCESS_KEY")?.takeIf { it.isNotBlank() }
            ?: local.getProperty("picovoice.accessKey")?.takeIf { it.isNotBlank() } ?: ""
        buildConfigField("String", "PICOVOICE_ACCESS_KEY",
            "\"" + accessKey.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
    }
    sourceSets.named("main") {
        java.directories.add("build/generated/joyrideArt")
        // Reuse the Hey Joyride model saved for the original Joyride app.
        assets.directories.add("../app/src/main/assets")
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
                buildConfigField("String", "PICOVOICE_ACCESS_KEY", "\"\"")
            }
        }
        release {
            isMinifyEnabled = false
            // Never distribute the developer's local wake-word credential.
            buildConfigField("String", "PICOVOICE_ACCESS_KEY", "\"\"")
        }
    }
}

dependencies {
    implementation("androidx.activity:activity:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("ai.picovoice:porcupine-android:4.0.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}

// Share the original OpenGL renderer without importing the ChatGPT account screens.
val syncJoyrideArt = tasks.register<Sync>("syncJoyrideArt") {
    from("../app/src/main/java") { include("inc/fun/joyride/art/*.java") }
    into(layout.buildDirectory.dir("generated/joyrideArt"))
}
tasks.named("preBuild") { dependsOn(syncJoyrideArt) }
