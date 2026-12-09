plugins { id("com.android.library") }

dependencies {
    implementation(project(":client"))
    implementation(project(":protocol"))
    testImplementation("junit:junit:4.13.2")
}
