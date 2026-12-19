import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

val nativeAbis: List<String> = providers.gradleProperty("native.abis")
    .map { it.split(',').map(String::trim).filter(String::isNotEmpty) }
    .getOrElse(listOf("arm64-v8a", "armeabi-v7a", "x86_64"))
val nativeProfile: String = providers.gradleProperty("native.profile").getOrElse("release")
val appMinSdk = 26
/** `-Pscreenshots`: also runs the Robolectric/Roborazzi screenshot tests (images in build/outputs/roborazzi). */
val screenshots: Boolean = providers.gradleProperty("screenshots").isPresent

/**
 * The key release builds are signed with: `spotifygood.signing.storeFile` (an absolute path) and
 * its `storePassword`, `keyAlias` and `keyPassword`, set in the builder's own
 * `~/.gradle/gradle.properties`, never in the repository (anyone holding the key can sign updates
 * of an installed app). Every build signed with one key installs over the others; without it the
 * build machine's debug key signs, which differs per machine.
 */
fun signingProperty(name: String): String? = providers.gradleProperty("spotifygood.signing.$name").orNull
val releaseKeyStore: String? = signingProperty("storeFile")

android {
    namespace = "com.taehagen.spotifygood"
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    signingConfigs {
        if (releaseKeyStore != null) {
            create("release") {
                storeFile = file(releaseKeyStore)
                storePassword = signingProperty("storePassword")
                keyAlias = signingProperty("keyAlias")
                keyPassword = signingProperty("keyPassword")
            }
        }
    }

    defaultConfig {
        applicationId = "com.taehagen.spotifygood"
        minSdk = appMinSdk
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
        ndk { abiFilters += nativeAbis }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // The release key when configured (releaseKeyStore), else the debug key, so
            // `assembleRelease` produces an installable APK out of the box.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        // Keep .so files uncompressed and page aligned (16 KB page size support).
        jniLibs.useLegacyPackaging = false
    }

    testOptions {
        unitTests {
            // Screenshot tests render with Robolectric (merged resources) and only run with
            // -Pscreenshots; the plain unit test run skips them.
            isIncludeAndroidResources = screenshots
            all { test ->
                // Robolectric fetches its Android runtime (android-all-instrumented, ~200 MB) itself
                // while the tests run, not through Gradle, into ~/.m2/repository on first use. The
                // plain run has Robolectric tests too (SpotifyPlayerPlaceholderTest), so every run
                // takes it from Maven Central's Google-hosted mirror: Maven Central rate-limits
                // shared CI addresses.
                test.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
                if (screenshots) {
                    test.systemProperty("roborazzi.test.record", "true")
                } else {
                    test.exclude("**/*ScreenshotTest*")
                }
            }
        }
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.media3.common.util.UnstableApi",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
        )
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.generateKotlin", "true")
}

/**
 * Builds the Rust engine (native/spotcore, librespot) with cargo-ndk for every configured ABI
 * and exposes the resulting `jniLibs` directory to AGP as generated sources.
 *
 * Requires `cargo` and `cargo-ndk` (`cargo install cargo-ndk`) plus the Rust Android targets
 * (`rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android`).
 */
abstract class CargoNdkTask @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Internal
    abstract val workspaceDir: DirectoryProperty

    @get:Input
    abstract val abis: ListProperty<String>

    @get:Input
    abstract val profile: Property<String>

    @get:Input
    abstract val minSdk: Property<Int>

    @get:Internal
    abstract val ndkDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun build() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        val args = buildList {
            add("ndk")
            abis.get().forEach { add("-t"); add(it) }
            add("-P"); add(minSdk.get().toString())
            add("-o"); add(out.absolutePath)
            add("build")
            add("-p"); add("spotcore")
            add("--locked")
            if (profile.get() == "release") add("--release")
        }
        exec.exec {
            workingDir = workspaceDir.get().asFile
            executable = "cargo"
            args(args)
            environment("ANDROID_NDK_HOME", ndkDirectory.get().asFile.absolutePath)
        }
    }
}

val nativeDir = rootProject.layout.projectDirectory.dir("native")
val cargoBuild = tasks.register<CargoNdkTask>("cargoBuild") {
    group = "build"
    description = "Builds the librespot native engine for ${nativeAbis.joinToString()}."
    workspaceDir.set(nativeDir)
    sources.from(
        nativeDir.file("Cargo.toml"),
        nativeDir.file("Cargo.lock"),
        nativeDir.dir("spotcore").asFileTree.matching { exclude("target/**") },
        nativeDir.dir("vendor").asFileTree,
    )
    abis.set(nativeAbis)
    profile.set(nativeProfile)
    minSdk.set(appMinSdk)
    ndkDirectory.set(androidComponents.sdkComponents.ndkDirectory)
    outputDir.set(layout.buildDirectory.dir("generated/jniLibs/cargo"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(cargoBuild, CargoNdkTask::outputDir)
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.material3.navigation.suite)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.mediarouter)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.palette.ktx)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.guava)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
}
