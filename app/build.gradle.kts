plugins {
    id("com.android.application") version "8.7.2"
    id("org.jetbrains.kotlin.android") version "2.0.21"
}

val releaseStore = providers.environmentVariable("RELEASE_STORE_FILE")
val releaseStorePassword = providers.environmentVariable("RELEASE_STORE_PASSWORD")
val releaseAlias = providers.environmentVariable("RELEASE_KEY_ALIAS")
val releaseKeyPassword = providers.environmentVariable("RELEASE_KEY_PASSWORD")
val releaseSigningReady = listOf(releaseStore, releaseStorePassword, releaseAlias, releaseKeyPassword)
    .all { it.orNull?.isNotBlank() == true }
val pipelineIid = providers.environmentVariable("CI_PIPELINE_IID").orNull
val pipelineCode = pipelineIid?.let {
    requireNotNull(it.toIntOrNull()?.takeIf { code -> code > 0 }) { "CI_PIPELINE_IID must be a positive Android version code" }
} ?: 1
val pipelineVersionName = pipelineIid?.let { iid ->
    val commitSha = requireNotNull(
        providers.environmentVariable("CI_COMMIT_SHA").orNull?.takeIf { sha -> sha.matches(Regex("[0-9a-f]{40}")) }
    ) { "CI_COMMIT_SHA must be a canonical 40-character lowercase SHA" }
    "5.9.0-p${iid}+${commitSha.take(8)}"
} ?: "5.9.0"

android {
    namespace = "com.weartak.plugin.somewearlabs"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.weartak.plugin.somewearlabs"
        minSdk = 30
        targetSdk = 34
        versionCode = pipelineCode
        versionName = pipelineVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { buildConfig = true }
    signingConfigs {
        if (releaseSigningReady) {
            create("approvedRelease") {
                storeFile = file(releaseStore.get())
                storePassword = releaseStorePassword.get()
                keyAlias = releaseAlias.get()
                keyPassword = releaseKeyPassword.get()
            }
        }
    }
    buildTypes {
        getByName("release") {
            signingConfig = if (releaseSigningReady) signingConfigs.getByName("approvedRelease") else null
        }
        create("offlineFixture") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".offlinefixture"
            versionNameSuffix = "-offlinefixture"
            matchingFallbacks += "debug"
            resValue("string", "app_name", "Somewear OFFLINE fixture")
            resValue("string", "launcher_name", "Somewear OFFLINE fixture")
            resValue("string", "development", "OFFLINE fixture: no account or radio")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { test ->
            if (gradle.extra.has("takArtifactoryUrl")) {
                test.systemProperty("robolectric.dependency.repo.id", "takArtifactory")
                test.systemProperty("robolectric.dependency.repo.url", gradle.extra["takArtifactoryUrl"]!!)
                test.systemProperty("robolectric.dependency.repo.username", gradle.extra["takArtifactoryUser"]!!)
                test.systemProperty("robolectric.dependency.repo.password", gradle.extra["takArtifactoryPassword"]!!)
            }
        }
    }
    testBuildType = "offlineFixture"
}

val requireReleaseSigning = tasks.register("requireReleaseSigning") {
    doLast {
        check(releaseSigningReady) {
            "Release packaging requires all four RELEASE_* signing environment variables; debug signing is never used."
        }
        check(file(releaseStore.get()).isFile) { "Configured release keystore file is unavailable" }
    }
}
tasks.configureEach {
    if (name == "preReleaseBuild") dependsOn(requireReleaseSigning)
}

dependencies {
    implementation(project(":sdk"))
    implementation("com.github.luben:zstd-jni:1.5.7-1@aar")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
    testRuntimeOnly("com.github.luben:zstd-jni:1.5.7-1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
