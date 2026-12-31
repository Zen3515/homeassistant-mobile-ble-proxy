plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val defaultVersionCode = 200
val defaultVersionName = "2.0"
val releaseVersionCode = providers.gradleProperty("releaseVersionCode")
    .orNull
    ?.toIntOrNull()
    ?: defaultVersionCode
val releaseVersionName = providers.gradleProperty("releaseVersionName")
    .orNull
    ?.ifBlank { defaultVersionName }
    ?: defaultVersionName
val releaseStoreFile = providers.gradleProperty("androidReleaseStoreFile")
    .orElse(providers.environmentVariable("ANDROID_RELEASE_STORE_FILE"))
    .orNull
val releaseStorePassword = providers.gradleProperty("androidReleaseStorePassword")
    .orElse(providers.environmentVariable("ANDROID_RELEASE_STORE_PASSWORD"))
    .orNull
val releaseKeyAlias = providers.gradleProperty("androidReleaseKeyAlias")
    .orElse(providers.environmentVariable("ANDROID_RELEASE_KEY_ALIAS"))
    .orNull
val releaseKeyPassword = providers.gradleProperty("androidReleaseKeyPassword")
    .orElse(providers.environmentVariable("ANDROID_RELEASE_KEY_PASSWORD"))
    .orNull
val hasReleaseSigning = !releaseStoreFile.isNullOrBlank() &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

android {
    namespace = "com.zen3515.homeassistant_mobile_ble_proxy"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    // F-Droid flags the encrypted Google Play dependency block in signed APKs.
    dependenciesInfo {
        includeInApk = false
    }

    defaultConfig {
        applicationId = "com.zen3515.homeassistant_mobile_ble_proxy"
        minSdk = 21
        targetSdk = 36
        versionCode = releaseVersionCode
        versionName = releaseVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(checkNotNull(releaseStoreFile))
                storePassword = checkNotNull(releaseStorePassword)
                keyAlias = checkNotNull(releaseKeyAlias)
                keyPassword = checkNotNull(releaseKeyPassword)
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
    lint {
        checkTestSources = true
    }
}

// AGP 9.5 looks in the AAR root for lint.jar. Its android-lint transform finds the extracted checks in jars/.
val lifecycleLint = libs.androidx.lifecycle.runtime.lint.get()
fun Configuration.bundledLintRules() = incoming.artifactView {
    isLenient = true
    attributes.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "android-lint")
    val lifecycleModule = lifecycleLint.module
    val lintVersion = lifecycleLint.version
    componentFilter { id ->
        id !is ModuleComponentIdentifier || id.moduleIdentifier != lifecycleModule || id.version == lintVersion
    }
}.files

val lifecycleLintClasspath = configurations.create("lifecycleLintClasspath") {
    isCanBeConsumed = false
    isTransitive = false
}
androidComponents.onVariants { variant ->
    dependencies.add("lintChecks", variant.runtimeConfiguration.bundledLintRules())
}

val composePlatform = configurations.create("composePlatform") {
    isCanBeConsumed = false
    isCanBeResolved = false
}
configurations.implementation { extendsFrom(composePlatform) }
configurations.androidTestImplementation { extendsFrom(composePlatform) }

dependencies {
    lifecycleLintClasspath(variantOf(libs.androidx.lifecycle.runtime.lint) { artifactType("aar") })
    lintChecks(lifecycleLintClasspath.bundledLintRules())
    composePlatform(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.protobuf.javalite)
    implementation(libs.bouncycastle.bcprov)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    testImplementation(libs.junit)
    testImplementation(libs.json)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
