plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.issisx.filemanager"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.issisx.filemanager"
        manifestPlaceholders["appLabel"] = "File Manager"
        minSdk = 35
        targetSdk = 35
        testInstrumentationRunner = "com.issisx.filemanager.CatalogCheck"
        versionCode = providers.environmentVariable("FILE_MANAGER_VERSION_CODE").orNull?.toInt() ?: 1
        versionName = providers.environmentVariable("FILE_MANAGER_VERSION_NAME").orNull ?: "0.1.0"
    }
    buildTypes {
        release {
            applicationIdSuffix = ".production"
            manifestPlaceholders["appLabel"] = "File Manager Production"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}
dependencies {
    implementation("com.google.android.gms:play-services-auth:22.0.0")
    implementation("androidx.core:core:1.15.0")
    implementation("com.google.mediapipe:tasks-text:0.10.26.1")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
}
