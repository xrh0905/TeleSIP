plugins {
    id("com.android.library")
}

android {
    namespace = "io.github.xrh0905.telesip.engine"
    compileSdk { version = release(37) }
    ndkVersion = "30.0.16248370"
    defaultConfig {
        minSdk = 34
        ndk { abiFilters.addAll(listOf("x86_64", "arm64-v8a")) }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":engine-api"))
}

// Keep SDK discovery consistent with AGP, including local.properties.
val androidSdk = androidComponents.sdkComponents.sdkDirectory
val nativeOffline = gradle.startParameter.isOffline
val sipDependencies = tasks.register<Exec>("buildSipDependencies") {
    workingDir(rootProject.projectDir)
    inputs.files(rootProject.fileTree("native") { include("*.ps1", "*.sh", "*.json", "*.cmake") })
    inputs.dir("src/main/cpp/patches")
    inputs.property("sdk", androidSdk.map { it.asFile.absolutePath })
    for (abi in listOf("x86_64", "arm64-v8a")) {
        val prefix = rootProject.layout.buildDirectory.dir("native/prefix/$abi")
        outputs.dir(prefix)
    }
    commandLine("pwsh", "-NoProfile", "-File", "native/build.ps1", "-Sdk", androidSdk.get().asFile)
    if (nativeOffline) args("-Offline")
}

tasks.matching { it.name.startsWith("configureCMake") || it.name.startsWith("buildCMake") }.configureEach {
    dependsOn(sipDependencies)
}
