import javax.inject.Inject
import java.net.URI
import java.security.DigestInputStream
import java.security.MessageDigest

import org.gradle.api.configuration.BuildFeatures

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room3)
}

interface InjectedBuildFeatures {
    @get:Inject
    val buildFeatures: BuildFeatures
}

val qaSideBySide = providers.gradleProperty("autplay.qaSideBySide").orNull == "true"
val qaAppLinksHost = providers.gradleProperty("autplay.qaAppLinksHost").orNull
val earlyStreamConnect = qaSideBySide && qaAppLinksHost == null &&
    providers.gradleProperty("autplay.streamConnect").orNull == "early"
val coldStreamConnect = qaSideBySide && qaAppLinksHost == null &&
    providers.gradleProperty("autplay.streamConnect").orNull == "cold"
if (qaAppLinksHost != null) {
    require(qaSideBySide && qaAppLinksHost.matches(Regex("[a-z0-9-]+(?:[.][a-z0-9-]+)+"))) {
        "A staging App Links host requires a valid hostname and a side-by-side QA build"
    }
}
val productionRelease = providers.gradleProperty("autplay.productionRelease").orNull == "true"
val releaseVersionCodeOverride = providers.gradleProperty("autplay.versionCode").orNull?.toInt()
val releaseVersionNameOverride = providers.gradleProperty("autplay.versionName").orNull
val releaseKeystorePath = providers.environmentVariable("AUTPLAY_ANDROID_KEYSTORE_PATH").orNull
val releaseKeystorePassword = providers.environmentVariable("AUTPLAY_ANDROID_KEYSTORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("AUTPLAY_ANDROID_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("AUTPLAY_ANDROID_KEY_PASSWORD").orNull
val releaseSigningInputs = listOf(
    releaseKeystorePath,
    releaseKeystorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
)
val releaseSigningEnabled = releaseSigningInputs.all { !it.isNullOrBlank() }
val buildFeatures = objects.newInstance<InjectedBuildFeatures>().buildFeatures

if (!releaseSigningEnabled && releaseSigningInputs.any { !it.isNullOrBlank() }) {
    throw GradleException("Production signing requires all AUTPLAY_ANDROID_* inputs")
}
if (releaseSigningEnabled && buildFeatures.configurationCache.active.get()) {
    throw GradleException("Production signing requires --no-configuration-cache")
}
if (productionRelease && qaSideBySide) {
    throw GradleException("Production release cannot use the QA side-by-side application ID")
}
if (
    productionRelease &&
    (releaseVersionCodeOverride == null || releaseVersionNameOverride.isNullOrBlank())
) {
    throw GradleException("Production release requires explicit versionCode and versionName")
}
if (productionRelease && !releaseSigningEnabled) {
    throw GradleException("Production release requires production signing inputs")
}

// Only the build machine may fetch the pinned model. The installed player never downloads speech assets.
abstract class PrepareVoiceModel : DefaultTask() {
    @get:InputFile @get:Optional @get:PathSensitive(PathSensitivity.NONE)
    abstract val archive: RegularFileProperty
    @get:OutputDirectory abstract val assets: DirectoryProperty

    @TaskAction
    fun prepare() {
        val name = "vosk-model-small-ru-0.22.zip"
        val output = assets.file(name).get().asFile
        val temp = temporaryDir.resolve(name)
        val digest = MessageDigest.getInstance("SHA-256")
        val source = archive.orNull?.asFile?.inputStream()
            ?: URI("https://alphacephei.com/vosk/models/$name").toURL().openConnection().apply {
                connectTimeout = 15000
                readTimeout = 60000
            }.getInputStream()
        DigestInputStream(source, digest).use { input ->
            temp.outputStream().use { input.copyTo(it) }
        }
        check(digest.digest().joinToString("") { "%02x".format(it) } ==
            "961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4")
        output.parentFile.mkdirs()
        temp.copyTo(output, overwrite = true)
    }
}

val prepareVoiceModel = tasks.register<PrepareVoiceModel>("prepareVoiceModel") {
    archive.set(layout.file(providers.gradleProperty("autplay.voiceModel").map { file(it) }))
    assets.set(layout.buildDirectory.dir("generated/voiceAssets"))
}
androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(prepareVoiceModel, PrepareVoiceModel::assets)
}

android {
    namespace = "app.autplay"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }
    buildToolsVersion = "36.1.0"

    defaultConfig {
        applicationId = when {
            qaAppLinksHost != null -> "app.autplay.qa.musicshare"
            qaSideBySide -> "app.autplay.qa"
            else -> "app.autplay"
        }
        manifestPlaceholders["musicShareHost"] = qaAppLinksHost ?: "api.autplay.win"
        buildConfigField("boolean", "EARLY_STREAM_CONNECT", earlyStreamConnect.toString())
        buildConfigField("boolean", "COLD_STREAM_CONNECT", coldStreamConnect.toString())
        minSdk = 26
        targetSdk = 36
        versionCode = 61
        versionName = "1.1.12"
        val overlapPlaybackStartup = qaSideBySide && qaAppLinksHost == null &&
            providers.gradleProperty("autplay.coldPreparation").orNull == "overlap"
        buildConfigField("boolean", "OVERLAP_PLAYBACK_STARTUP", overlapPlaybackStartup.toString())
        val streamWindow = providers.gradleProperty("autplay.streamWindow").orNull
            ?.takeIf { qaSideBySide && qaAppLinksHost == null && !earlyStreamConnect &&
                !coldStreamConnect && !overlapPlaybackStartup && it in setOf("fixed48", "48to192") }
        buildConfigField("String", "STREAM_WINDOW", "\"${streamWindow.orEmpty()}\"")
        releaseVersionCodeOverride?.let { versionCode = it }
        releaseVersionNameOverride?.let { versionName = it }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseSigningEnabled) {
            create("autplayProduction") {
                storeFile = file(requireNotNull(releaseKeystorePath))
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            if (releaseSigningEnabled) {
                signingConfig = signingConfigs.getByName("autplayProduction")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        create("trustedLan") {
            initWith(getByName("release"))
            // The packaged personal-server topology is deliberately limited to a trusted
            // RFC1918 LAN and plain HTTP. Keep that exception opt-in and machine-visible.
            applicationIdSuffix = ".lan"
            isDebuggable = true
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }

    // Compile the shared theme against AndroidX Compose on Android and JetBrains Compose on desktop.
    sourceSets.named("main") {
        resources.srcDir("../../server/src/autplay/domain/labels")
        kotlin.directories += "../../shared/ui/src/commonMain/kotlin/app/autplay/ui/theme"
        kotlin.directories += "../../shared/ui/src/jvmMain/kotlin/app/autplay/wave"
        kotlin.directories += "../../shared/ui/src/jvmMain/kotlin/app/autplay/welcome"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // JNA also ships obsolete ABIs without a matching recognizer or SQLite runtime.
    packaging.jniLibs.excludes += setOf(
        "lib/armeabi/libjnidispatch.so",
        "lib/mips/libjnidispatch.so",
        "lib/mips64/libjnidispatch.so",
    )

    bundle {
        language {
            // The in-app language picker must retain every bundled translation at runtime.
            enableSplit = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = true
        disable += setOf("AndroidGradlePluginVersion", "GradleDependency")
        warningsAsErrors = true
    }
}


room3 {
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    implementation(project(":shared:domain"))
    implementation(project(":shared:application"))
    val composeBom = platform(libs.androidx.compose.bom)

    implementation(composeBom)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.room3.runtime)
    implementation(libs.androidx.sqlite.bundled)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.java.json.canonicalization)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.work.runtime)
    // Upgrade-only unregister API. No receiver, registration, or delivery service is installed.
    implementation(libs.unifiedpush.connector) {
        exclude(group = "com.google.crypto.tink", module = "tink")
    }
    implementation(libs.google.tink.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.database)
    implementation(libs.androidx.media3.datasource)
    implementation(libs.androidx.media3.okhttp)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)
    implementation(libs.vosk.android)
    implementation(libs.squareup.okhttp)
    implementation(libs.zxing.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    ksp(libs.androidx.room3.compiler)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    testImplementation(libs.junit4)
    testImplementation(libs.squareup.okhttp.mockwebserver)
    androidTestImplementation(composeBom)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.core.ktx)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    // Compose's older transitive Espresso uses InputManager.getInstance, removed in API 37.
    androidTestImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(libs.androidx.room3.testing)
    androidTestImplementation(libs.squareup.okhttp.mockwebserver)
}
