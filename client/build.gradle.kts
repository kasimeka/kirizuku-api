plugins {
    id("com.android.library")
}

dependencies {
    api(project(":protocol"))
    compileOnly("dev.rikka.hidden:stub:4.4.0")
}
