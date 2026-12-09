plugins {
    id("com.android.library")
    id("dev.rikka.tools.refine")
}

dependencies {
    api(project(":protocol"))
    implementation(project(":kish"))
    implementation(project(":log"))
    implementation("dev.rikka.hidden:compat:4.4.0")
    implementation("dev.rikka.tools.refine:runtime:4.4.0")
    compileOnly("dev.rikka.hidden:stub:4.4.0")
}

dependencies { testImplementation("junit:junit:4.13.2") }
