// Unused-dependency check: `buildHealth` with this as `--init-script`, run by scripts/check.sh.
// Applied from outside the build so the slices never depend on it; its artifacts are still in
// verification-metadata.xml.
beforeProject {
    if (this == rootProject) {
        buildscript.repositories.gradlePluginPortal()
        buildscript.dependencies.add("classpath", "com.autonomousapps:dependency-analysis-gradle-plugin:3.21.0")
    }
}

afterProject {
    pluginManager.apply("com.autonomousapps.dependency-analysis")
    if (this == rootProject) {
        extensions.getByName("dependencyAnalysis").withGroovyBuilder {
            "issues" { "all" { "onAny" { "severity"("fail") } } }
        }
    }
}
