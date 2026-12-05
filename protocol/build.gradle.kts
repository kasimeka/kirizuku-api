plugins {
    id("com.android.library")
}

android {
    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures {
        aidl = true
    }
    installation {
        installOptions += listOf("--user", "0")
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestRuntimeOnly("androidx.test:runner:1.7.0")
}
