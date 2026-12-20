import java.util.Properties
import javax.inject.Inject

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

/** Phones (64- and 32-bit ARM) and the x86_64 emulator. */
val rustAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

android {
    namespace = "dev.clumsydroid"
    compileSdk = 37
    // For the Rust engine (rust/clumsy-core), built by cargo-ndk below.
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "dev.clumsydroid"
        minSdk = 26
        targetSdk = 36
        versionCode = 6
        versionName = "0.5.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The ABIs the Rust engine is built for; JNA's own library comes for these only.
        ndk { abiFilters += rustAbis }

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

// ---- The Rust engine: the packet path (rust/: tunnel-core under clumsy-core) ----
// Needs cargo, cargo-ndk and the Rust targets for rustAbis (rustup target add ...).

val rustWorkspace = rootProject.file("rust")
val rustCrate = File(rustWorkspace, "clumsy-core")

/** Builds libclumsy_core.so for each ABI into outDir/<abi>/ (release: the loop must be fast in debug builds too). */
abstract class CargoNdk @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sources: ConfigurableFileCollection
    @get:Input abstract val abis: ListProperty<String>
    @get:Internal abstract val crate: DirectoryProperty
    @get:Internal abstract val ndk: DirectoryProperty
    /** The NDK in use (its directory is named after the version): a new one rebuilds. */
    @get:Input val ndkName: String get() = ndk.get().asFile.name
    @get:OutputDirectory abstract val outDir: DirectoryProperty

    @TaskAction
    fun build() {
        outDir.get().asFile.deleteRecursively()
        exec.exec {
            workingDir = crate.get().asFile
            environment("ANDROID_NDK_HOME", ndk.get().asFile.absolutePath)
            commandLine(listOf("cargo", "ndk") + abis.get().flatMap { listOf("-t", it) } +
                listOf("-o", outDir.get().asFile.absolutePath, "build", "--release", "--lib"))
        }
    }
}

/** Generates the Kotlin side of the UniFFI interface from a host build of the crate. */
abstract class UniffiBindings @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sources: ConfigurableFileCollection
    @get:Internal abstract val crate: DirectoryProperty
    /** The workspace's target directory, where the host build lands. */
    @get:Internal abstract val targetDir: DirectoryProperty
    @get:OutputDirectory abstract val outDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val dir = crate.get().asFile
        outDir.get().asFile.deleteRecursively()
        exec.exec { workingDir = dir; commandLine("cargo", "build", "--lib") }
        val lib = File(targetDir.get().asFile, "debug/" + System.mapLibraryName("clumsy_core"))
        exec.exec {
            workingDir = dir
            commandLine("cargo", "run", "--features", "bindgen", "--bin", "uniffi-bindgen", "--",
                "generate", "--library", lib.absolutePath, "--language", "kotlin", "--no-format",
                "--out-dir", outDir.get().asFile.absolutePath)
        }
    }
}

fun rustSources() = files(
    File(rustWorkspace, "Cargo.toml"), File(rustWorkspace, "Cargo.lock"),
    File(rustWorkspace, "tunnel-core/src"), File(rustWorkspace, "tunnel-core/Cargo.toml"),
    File(rustCrate, "src"), File(rustCrate, "Cargo.toml"), File(rustCrate, "uniffi-bindgen.rs"),
)

val cargoNdk = tasks.register<CargoNdk>("cargoNdk") {
    sources.from(rustSources())
    abis.set(rustAbis)
    crate.set(rustCrate)
    ndk.set(androidComponents.sdkComponents.ndkDirectory)
    outDir.set(layout.buildDirectory.dir("rust/jniLibs"))
}

val uniffiBindings = tasks.register<UniffiBindings>("uniffiBindings") {
    sources.from(rustSources())
    crate.set(rustCrate)
    targetDir.set(File(rustWorkspace, "target"))
    outDir.set(layout.buildDirectory.dir("generated/uniffi/kotlin"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(cargoNdk, CargoNdk::outDir)
        variant.sources.kotlin?.addGeneratedSourceDirectory(uniffiBindings, UniffiBindings::outDir)
    }
}

dependencies {
    // UniFFI's Kotlin bindings call the Rust library through JNA (Apache-2.0 / LGPL-2.1).
    implementation("net.java.dev.jna:jna:5.17.0@aar")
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
