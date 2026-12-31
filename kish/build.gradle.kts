plugins { id("com.android.library") }

android {
    ndkVersion = "29.0.14206865"
    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    installation { installOptions += listOf("--user", "0") }
    externalNativeBuild {
        cmake {
            path = file("src/main/rust/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    implementation(project(":protocol"))
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestRuntimeOnly("androidx.test:runner:1.7.0")
}
