plugins { id("com.android.library") }

dependencies {
    implementation(project(":client"))
    implementation(project(":protocol"))
}
