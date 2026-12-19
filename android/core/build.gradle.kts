plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.vtuli8709.nookstead.core"
    compileSdk = 36

    defaultConfig {
        minSdk = 21
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        // Android unit tests have no android.jar implementation. The real
        // org.json library is added below for tests, but returnDefaultValues
        // keeps any other stubbed platform call from exploding.
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    testImplementation(libs.junit)
    // android.jar only stubs org.json on the unit-test classpath.
    testImplementation(libs.org.json)
}

// The LAN integration test only runs when a real desktop server address is
// supplied, so ordinary `:core:test` stays hermetic.
tasks.withType<Test>().configureEach {
    listOf("nookstead.testBase", "nookstead.testCode").forEach { key ->
        providers.gradleProperty(key).orNull?.let { systemProperty(key, it) }
    }
    testLogging {
        events("passed", "skipped", "failed")
    }
}
