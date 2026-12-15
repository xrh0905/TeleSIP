plugins {
    id("com.android.library")
}

android {
    namespace = "io.github.xrh0905.telesip.platform"
    compileSdk { version = release(37) }
    ndkVersion = "30.0.16248370"
    defaultConfig {
        minSdk = 34
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":engine-api"))
    api("androidx.datastore:datastore-preferences:1.2.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
