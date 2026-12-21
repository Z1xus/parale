import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val local =
    Properties().apply {
        val file = rootProject.file("local.properties")
        if (file.exists()) file.inputStream().use(::load)
    }

val commits =
    providers
        .exec {
            commandLine("git", "rev-list", "--count", "HEAD")
            isIgnoreExitValue = true
        }.standardOutput.asText

android {
    namespace = "us.z1x.parale"
    compileSdk = 37
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "us.z1x.parale"
        minSdk = 33
        ndk.abiFilters += listOf("arm64-v8a", "x86_64")
        targetSdk = 37
        versionCode = commits.get().trim().toIntOrNull() ?: 1
        versionName = System.getenv("PARALE_VERSION")?.takeIf { it.isNotBlank() } ?: "0.1.$versionCode"
        buildConfigField("String", "GITHUB_REPO", "\"z1xus/parale\"")
        Regex("""\.(\w+) = "(#\p{XDigit}{6})"""").findAll(rootProject.file("../palette.zon").readText()).forEach {
            resValue("color", "palette_${it.groupValues[1]}", it.groupValues[2])
        }
    }

    val keystore = local.getProperty("parale.keystore")
    if (keystore != null) {
        signingConfigs {
            create("release") {
                storeFile = file(keystore)
                storePassword = System.getenv("PARALE_KEYSTORE_PASSWORD")
                keyAlias = "parale"
                keyPassword = System.getenv("PARALE_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName(if (keystore != null) "release" else "debug")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    sourceSets.getByName("main").jniLibs.directories.add("../../zig-out/android")
    packaging.jniLibs.useLegacyPackaging = true

    buildFeatures {
        compose = true
        buildConfig = true
        resValues = true
    }
}

val zig =
    tasks.register<Exec>("zig") {
        workingDir = rootDir.parentFile
        val ndk = androidComponents.sdkComponents.ndkDirectory
        doFirst { commandLine("zig", "build", "android", "-Dndk=${ndk.get().asFile}") }
    }
tasks.named("preBuild") { dependsOn(zig) }

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.coroutines.android)
    implementation(libs.arcore)
    implementation(libs.opencv)
}
