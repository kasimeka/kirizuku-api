plugins {
    id("com.android.library")
}

// A dead server's DeadObjectException is made in the tests; android.jar's stubs only construct with defaults on.
android { testOptions { unitTests.isReturnDefaultValues = true } }

dependencies {
    api(project(":protocol"))
    compileOnly("dev.rikka.hidden:stub:4.4.0")
    testImplementation("junit:junit:4.13.2")
}
