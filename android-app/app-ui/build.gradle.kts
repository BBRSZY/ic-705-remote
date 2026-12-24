plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace = "com.ic705.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ic705.app"
        minSdk = 25
        targetSdk = 34
        versionCode = 4
        versionName = "0.4.0"
        setProperty("archivesBaseName", "IC705_remote")
    }

    flavorDimensions += "edition"
    productFlavors {
        create("bodycam") {
            dimension = "edition"
            applicationIdSuffix = ".bodycam"
            versionNameSuffix = "-bodycam"
        }
        create("generic") {
            dimension = "edition"
            applicationIdSuffix = ".generic"
            versionNameSuffix = "-generic"
        }
    }

    buildFeatures {
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("started", "passed", "failed", "skipped")
        showStandardStreams = false
    }
}

dependencies {
    implementation(project(":core-protocol"))
    implementation(project(":core-transport"))
    implementation(project(":core-audio"))
    implementation(project(":core-hardware"))
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
