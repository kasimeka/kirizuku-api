plugins {
    id("com.android.library")
    id("dev.rikka.tools.refine")
}

android {
    defaultConfig { testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    installation { installOptions += listOf("--user", "0") }
}

dependencies {
    api(project(":protocol"))
    implementation(project(":kish"))
    implementation(project(":log"))
    implementation("dev.rikka.hidden:compat:4.4.0")
    implementation("dev.rikka.tools.refine:runtime:4.4.0")
    compileOnly("dev.rikka.hidden:stub:4.4.0")
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestRuntimeOnly("androidx.test:runner:1.7.0")
}
