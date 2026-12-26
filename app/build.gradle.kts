plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val bindPluginPermission = providers.gradleProperty("asterBindPluginPermission")
    .orElse("com.weartak.plugin.permission.BIND_PLUGIN")
val ciIdentityVariables = listOf(
    "CI", "GITLAB_CI", "CI_PIPELINE_IID", "CI_PIPELINE_ID", "CI_JOB_ID",
    "CI_COMMIT_SHA", "CI_COMMIT_SHORT_SHA"
)
val isCi = ciIdentityVariables.any { providers.environmentVariable(it).isPresent }
val pipelineIid = providers.environmentVariable("CI_PIPELINE_IID").orNull
val commitSha = providers.environmentVariable("CI_COMMIT_SHA").orNull
val shortSha = providers.environmentVariable("CI_COMMIT_SHORT_SHA").orNull
val ciVersionCode = if (isCi) {
    require(pipelineIid != null && pipelineIid.matches(Regex("[1-9][0-9]*"))) {
        "CI_PIPELINE_IID must be a positive integer."
    }
    require(commitSha != null && commitSha.matches(Regex("[0-9a-f]{40}"))) {
        "CI_COMMIT_SHA must be a full lowercase SHA."
    }
    require(shortSha == null || shortSha == commitSha.take(8)) {
        "CI_COMMIT_SHORT_SHA must match CI_COMMIT_SHA."
    }
    pipelineIid.toIntOrNull() ?: error("CI_PIPELINE_IID exceeds the Android version code range.")
} else {
    1
}
val qualificationAbi = providers.gradleProperty("asterQualificationAbi").orNull
if (qualificationAbi != null && (
        qualificationAbi !in setOf("arm64-v8a", "armeabi-v7a") ||
            gradle.startParameter.taskNames != listOf(":app:assembleDebug")
        )
) {
    error("asterQualificationAbi is restricted to arm64-v8a or armeabi-v7a for :app:assembleDebug.")
}

android {
    namespace = "com.weartak.plugin.aster"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.weartak.plugin.aster"
        minSdk = 30
        targetSdk = 34
        versionCode = ciVersionCode
        versionName = if (isCi) "5.9.0-p$pipelineIid+${commitSha!!.take(8)}" else "5.9.0"
        manifestPlaceholders["bindPluginPermission"] = bindPluginPermission.get()
        if (qualificationAbi != null) {
            ndk {
                abiFilters.add(qualificationAbi)
            }
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    val releaseKeystore = providers.environmentVariable("WEARTAK_RELEASE_KEYSTORE_FILE").orNull
    if (releaseKeystore != null) {
        fun signingValue(name: String): String =
            providers.environmentVariable(name).orNull?.takeIf(String::isNotBlank)
                ?: error("Missing release signing variable: $name")
        val releaseSigning = signingConfigs.create("weartakRelease") {
            storeFile = rootProject.file(releaseKeystore).also {
                check(it.isFile) { "WearTAK release keystore missing." }
            }
            storePassword = signingValue("RELEASE_STORE_PASSWORD")
            keyAlias = signingValue("RELEASE_KEY_ALIAS")
            keyPassword = signingValue("RELEASE_KEY_PASSWORD")
        }
        buildTypes.getByName("release").signingConfig = releaseSigning
    }

    buildTypes.create("dev") {
        initWith(buildTypes.getByName("release"))
        applicationIdSuffix = ".dev"
        manifestPlaceholders["bindPluginPermission"] = "com.weartak.wearos.dev.permission.BIND_PLUGIN"
        signingConfig = null
        matchingFallbacks += listOf("release")
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            if (gradle.extra.has("takArtifactoryUrl")) {
                it.systemProperty("robolectric.dependency.repo.url", gradle.extra["takArtifactoryUrl"]!!)
                it.systemProperty("robolectric.dependency.repo.username", gradle.extra["takArtifactoryUser"]!!)
                it.systemProperty("robolectric.dependency.repo.password", gradle.extra["takArtifactoryPassword"]!!)
            }
        }
    }

    val legalAssets by tasks.registering(Sync::class) {
        from(rootProject.projectDir) {
            include("LICENSE", "NOTICE", "third_party/**/LICENSE*", "third_party/**/*NOTICES*")
            include("third_party/**/*PROVENANCE.md")
        }
        val nativeLibs = providers.gradleProperty("asterJniLibsDir")
        if (nativeLibs.isPresent) {
            from(file(nativeLibs.get()).resolveSibling("native-notices")) {
                into("native-dependencies")
            }
        }
        into(layout.buildDirectory.dir("generated/legalAssets/legal"))
    }
    android.sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/legalAssets"))
    tasks.named("preBuild") { dependsOn(legalAssets) }
}

dependencies {
    debugImplementation(files("libs/weartak-plugin-sdk-debug.aar"))
    releaseImplementation(files("libs/weartak-plugin-sdk-release.aar"))
    "devImplementation"(files("libs/weartak-plugin-sdk-release.aar"))
    implementation(project(":spike:android"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
