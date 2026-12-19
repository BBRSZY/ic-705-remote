plugins {
    id("com.android.library")
    kotlin("android")
}

android {
    namespace = "com.ic705.transport"
    compileSdk = 34

    defaultConfig {
        minSdk = 25
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// 把 -Dmock.* 与 -Dreal.* 转发给单元测试 JVM，供 mock 集成测试与真机只读联调使用。
tasks.withType<Test>().configureEach {
    listOf("mock.host", "mock.port", "real.host", "real.port", "real.user", "real.password").forEach { key ->
        val value = System.getProperty(key) ?: project.findProperty(key)?.toString()
        if (value != null) systemProperty(key, value)
    }
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = false
    }
}

dependencies {
    api(project(":core-protocol"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
