import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val repoDir = rootDir.parentFile!!
val ndk = "28.2.13676358"
val oldestAndroid = 26

// -Pabis=arm64-v8a builds for one kind of phone only, which is quicker while working on the app
val phoneAbis = providers.gradleProperty("abis").getOrElse("arm64-v8a,armeabi-v7a,x86_64").split(",")

android {
    namespace = "com.rustyfiles.android"
    compileSdk = 36
    ndkVersion = ndk
    defaultConfig {
        applicationId = "com.rustyfiles.android"
        minSdk = oldestAndroid
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += phoneAbis }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.03.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // plays video and music in the app
    implementation("androidx.media3:media3-exoplayer:1.10.2")
    implementation("androidx.media3:media3-ui:1.10.2")
    // what UniFFI's Kotlin calls the Rust library through
    implementation("net.java.dev.jna:jna:5.19.1@aar")
    testImplementation("junit:junit:4.13.2")
}

/** crates/rf-mobile for each kind of phone, and the Kotlin that calls it. */
abstract class RustCore @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:Input abstract val abis: ListProperty<String>
    @get:Input abstract val minSdk: Property<Int>
    @get:Internal abstract val repo: DirectoryProperty
    @get:Internal abstract val ndk: DirectoryProperty
    @get:OutputDirectory abstract val libraries: DirectoryProperty
    @get:OutputDirectory abstract val bindings: DirectoryProperty

    @TaskAction
    fun build() {
        // (Android Studio on a Mac does not see the PATH of the shell)
        val cargo = File(System.getProperty("user.home"), ".cargo/bin/cargo").takeIf { it.canExecute() }?.path ?: "cargo"
        val bin = ndk.get().asFile.resolve("toolchains/llvm/prebuilt").listFiles().orEmpty().single { it.isDirectory }.resolve("bin")
        val exe = if (System.getProperty("os.name").startsWith("Windows")) ".cmd" else ""
        val target = repo.get().asFile.resolve("target/mobile")
        val manifest = listOf("--manifest-path", "crates/rf-mobile/Cargo.toml", "--target-dir", target.path)
        libraries.get().asFile.deleteRecursively()
        var library: File? = null
        for (abi in abis.get()) {
            val (triple, clang) = when (abi) {
                "arm64-v8a" -> "aarch64-linux-android" to "aarch64-linux-android"
                "armeabi-v7a" -> "armv7-linux-androideabi" to "armv7a-linux-androideabi"
                "x86_64" -> "x86_64-linux-android" to "x86_64-linux-android"
                else -> error("unknown ABI $abi")
            }
            val linker = bin.resolve("$clang${minSdk.get()}-clang$exe").path
            exec.exec {
                workingDir(repo)
                environment("CC_${triple.replace('-', '_')}", linker)
                environment("AR_${triple.replace('-', '_')}", bin.resolve("llvm-ar").path)
                environment("CARGO_TARGET_${triple.replace('-', '_').uppercase()}_LINKER", linker)
                commandLine(listOf(cargo, "build", "--locked", "--release", "--lib", "--target", triple) + manifest)
            }
            library = target.resolve("$triple/release/librf_mobile.so")
            library.copyTo(libraries.get().asFile.resolve("$abi/librf_mobile.so"), overwrite = true)
        }
        exec.exec {
            workingDir(repo.dir("crates/rf-mobile"))
            commandLine(
                listOf(cargo, "run", "-q", "--locked", "--features", "bindgen", "--bin", "uniffi-bindgen", "--target-dir", target.path) +
                    listOf("--", "generate", "--library", library!!.path, "--language", "kotlin", "--no-format") +
                    listOf("--out-dir", bindings.get().asFile.path),
            )
        }
    }
}

/** The shared crates' own texts in the interface's language, as for the Mac app (issue 1225). */
abstract class CoreTexts @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:Internal abstract val repo: DirectoryProperty
    @get:OutputDirectory abstract val assets: DirectoryProperty

    @TaskAction
    fun make() {
        assets.get().asFile.resolve("core-texts.json").outputStream().use { out ->
            exec.exec {
                workingDir(repo)
                commandLine("python3", "macos/tools/core_texts.py", ".", "macos/Localization")
                standardOutput = out
            }
        }
    }
}

// (cargo knows best what has to be built again)
val rustCore = tasks.register<RustCore>("rustCore") {
    outputs.upToDateWhen { false }
    abis = phoneAbis
    minSdk = oldestAndroid
    repo = repoDir
    ndk = androidComponents.sdkComponents.ndkDirectory
}
val coreTexts = tasks.register<CoreTexts>("coreTexts") {
    outputs.upToDateWhen { false }
    repo = repoDir
}

androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(rustCore, RustCore::libraries)
    variant.sources.kotlin?.addGeneratedSourceDirectory(rustCore, RustCore::bindings)
    variant.sources.assets?.addGeneratedSourceDirectory(coreTexts, CoreTexts::assets)
}
