plugins {
    id("com.android.library")
}

android {
    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
    }
    buildFeatures {
        aidl = true
    }
}

dependencies { testImplementation("junit:junit:4.13.2") }
