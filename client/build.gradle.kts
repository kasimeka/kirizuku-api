plugins {
    id("com.android.library")
}

// A dead server's DeadObjectException is made in the tests; android.jar's stubs only construct with defaults on.
android {
    defaultConfig { testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    installation { installOptions += listOf("--user", "0") }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    api(project(":protocol"))
    compileOnly("dev.rikka.hidden:stub:4.4.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestRuntimeOnly("androidx.test:runner:1.7.0")
}
