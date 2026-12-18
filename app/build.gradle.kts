import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.clumsydroid"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.clumsydroid"
        minSdk = 26
        targetSdk = 36
        versionCode = 5
        versionName = "0.4.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Opt-in crash reports and session summaries go to this server (see server/ and
        // docs/privacy.md). Set usage.url and usage.token in local.properties, or the
        // CLUMSY_USAGE_URL and CLUMSY_USAGE_TOKEN environment variables. Without a URL the
        // build has no usage data at all: no question, no network calls.
        val local = rootProject.file("local.properties").takeIf { it.exists() }
            ?.let { f -> Properties().apply { f.inputStream().use(::load) } }
        fun setting(key: String, env: String) = (System.getenv(env) ?: local?.getProperty(key) ?: "").trim()
        val usageUrl = setting("usage.url", "CLUMSY_USAGE_URL").trimEnd('/')
        require(usageUrl.isEmpty() || usageUrl.startsWith("https://") || usageUrl.startsWith("http://10.0.2.2")) {
            "usage.url must use https"
        }
        buildConfigField("String", "USAGE_URL", "\"$usageUrl\"")
        buildConfigField("String", "USAGE_TOKEN", "\"${setting("usage.token", "CLUMSY_USAGE_TOKEN")}\"")
    }

    // Release signing comes from keystore.properties at the repo root (not committed:
    // storeFile, storePassword, keyAlias, keyPassword). Without it the release build is unsigned.
    val keystore = rootProject.file("keystore.properties").takeIf { it.exists() }
        ?.let { f -> Properties().apply { f.inputStream().use(::load) } }
    signingConfigs {
        if (keystore != null) create("release") {
            storeFile = rootProject.file(keystore.getProperty("storeFile"))
            storePassword = keystore.getProperty("storePassword")
            keyAlias = keystore.getProperty("keyAlias")
            keyPassword = keystore.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            // R8: shrink, optimize and obfuscate the code, then drop unused resources.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keystore != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    // Only English and Indonesian text in the app; drop other languages from the libraries.
    androidResources {
        localeFilters += listOf("en", "in")
    }

    // Files only build tools or reflection read: licenses, library versions, Kotlin metadata.
    packaging {
        resources.excludes += listOf(
            "META-INF/**/LICENSE*", "META-INF/*.version", "META-INF/*.kotlin_module",
            "kotlin/**", "DebugProbesKt.bin", "**/*.properties",
        )
    }

    // No Google-encrypted dependency block in the APK or bundle: F-Droid and IzzyOnDroid
    // cannot read it and flag it.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.annotation:annotation:1.9.1")
    // Crash reports (Apache-2.0), sent only with consent and only to our own server.
    implementation("ch.acra:acra-http:5.14.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")

    androidTestImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
