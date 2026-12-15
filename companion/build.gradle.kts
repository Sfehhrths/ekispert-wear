import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// ../keystore.properties (git-ignored): storeFile / storePassword / keyAlias / keyPassword.
// Same key for debug and release so reinstalls never require an uninstall.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "dev.sfehhrths.ekispertwear"
    compileSdk = 36

    defaultConfig {
        // Must match CompanionBridge.COMPANION_PACKAGE in the Morphe extension.
        applicationId = "dev.sfehhrths.ekispertwear"
        minSdk = 32
        targetSdk = 36
        versionCode = (project.findProperty("appVersionCode") as String?)?.toIntOrNull() ?: 1
        versionName = (project.findProperty("appVersionName") as String?) ?: "0.1.0"
    }

    signingConfigs {
        if (keystoreProps.containsKey("storeFile")) {
            create("shared") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        val shared = signingConfigs.findByName("shared")
        debug {
            if (shared != null) signingConfig = shared
        }
        release {
            isMinifyEnabled = false
            if (shared != null) signingConfig = shared
        }
    }

    buildFeatures {
        compose = true
    }

    androidResources {
        // The embedded watch APK (assets/wear.apk) is read with AssetManager.openFd(), which
        // needs it stored uncompressed.
        noCompress += "apk"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

kotlin {
    jvmToolchain(21)
}

/**
 * Copies the watch APK of the same build type into this app's assets as `wear.apk`, so the phone
 * can hand it to the watch for self-update (see wear/WearUpdate.kt). Both APKs come from the same
 * Gradle invocation, hence the same versionCode.
 */
abstract class EmbedWearApk : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val apks: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun embed() {
        val apk = apks.files.singleOrNull() ?: error("expected exactly one wear APK, got ${apks.files}")
        val out = outputDir.get().asFile
        out.listFiles()?.forEach { it.deleteRecursively() }
        apk.copyTo(File(out, "wear.apk"), overwrite = true)
    }
}

androidComponents {
    onVariants { variant ->
        val cap = variant.name.replaceFirstChar { it.uppercase() }
        val embed = tasks.register<EmbedWearApk>("embedWearApk$cap") {
            dependsOn(":wear:assemble$cap")
            apks.from(fileTree(rootProject.file("wear/build/outputs/apk/${variant.name}")) { include("*.apk") })
        }
        variant.sources.assets?.addGeneratedSourceDirectory(embed, EmbedWearApk::outputDir)
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.play.services)
    implementation(libs.play.services.wearable)

    implementation(platform(libs.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
}
