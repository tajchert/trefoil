plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.baselineprofile) apply false
}

// JVM timing tests (docs/reference/perf-measurement.md) run one smoke pass in the fast tier; `-Ptrefoil.perf` turns on
// warm-up and measured iterations and prints the medians. Perf runs are never up-to-date or cached.
subprojects {
    tasks.withType<Test>().configureEach {
        if (providers.gradleProperty("trefoil.perf").isPresent) {
            systemProperty("trefoil.perf", "true")
            testLogging.showStandardStreams = true
            outputs.upToDateWhen { false }
            outputs.cacheIf { false }
        }
    }
}
