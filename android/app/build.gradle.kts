import java.util.Properties

plugins { alias(libs.plugins.android.application); alias(libs.plugins.compose.compiler); alias(libs.plugins.kotlin.serialization); alias(libs.plugins.baselineprofile) }

// Adapted from Flocket's release signing setup (Apache-2.0). See docs/RELEASING.md.
val keystoreProperties = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use(::load)
}
fun signingValue(property: String, name: String): String? =
    (keystoreProperties.getProperty(property) ?: System.getenv(name) ?: providers.gradleProperty(name).orNull)
        ?.takeIf { it.isNotBlank() }

val releaseStoreFile = signingValue("storeFile", "TREFOIL_KEYSTORE_FILE")
val releaseStorePassword = signingValue("storePassword", "TREFOIL_KEYSTORE_PASSWORD")
val releaseKeyAlias = signingValue("keyAlias", "TREFOIL_KEY_ALIAS")
val releaseKeyPassword = signingValue("keyPassword", "TREFOIL_KEY_PASSWORD")
// Shown under the version on Machines. Release builds only: a hash in debug's BuildConfig would miss the build cache on every commit.
// Empty without git or outside a checkout. A release.sh build names the commit its chore(release) commit sits on.
val sourceCommit: String = runCatching {
    providers.exec { commandLine("git", "rev-parse", "--short=9", "HEAD"); workingDir = rootDir; isIgnoreExitValue = true }.standardOutput.asText.get().trim()
}.getOrDefault("").takeIf { it.matches(Regex("[0-9a-f]+")) }.orEmpty()

val hasReleaseSigning = listOf(releaseStoreFile, releaseStorePassword, releaseKeyAlias, releaseKeyPassword).all { it != null }

android {
    namespace = "com.tajchert.trefoil"
    compileSdk = 37
    defaultConfig { applicationId = "com.tajchert.trefoil"; minSdk = 29; targetSdk = 37; versionCode = 70; versionName = "0.45.0"; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"; buildConfigField("String", "COMMIT", "\"\"") }
    buildFeatures { compose = true; buildConfig = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Compose Preview Screenshot Testing via AGP test suites; see src/screenshotTest/.../screenshots/README.md.
        screenshotTests.create("screenshotTest") {
            engineVersion = libs.versions.screenshot.get()
            targetVariants.add("debug")
            dependencies {
                implementation(project.dependencies.platform(libs.compose.bom))
                implementation(libs.compose.ui.tooling)
                implementation(libs.screenshot.validation.api)
            }
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            buildConfigField("String", "COMMIT", "\"$sourceCommit\"")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21 }
    if (hasReleaseSigning) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("release")
    }
}
// Core models live in plain JVM modules the Compose compiler never sees; the config marks their value types stable.
// Opt-in reports for finding skippable/unstable composables: ./gradlew :app:compileDebugKotlin -Ptrefoil.composeReports
composeCompiler {
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose-stability.conf"))
    if (providers.gradleProperty("trefoil.composeReports").isPresent) {
        reportsDestination = layout.buildDirectory.dir("compose-reports")
        metricsDestination = layout.buildDirectory.dir("compose-reports")
    }
}
// One screenshot run renders every preview in a single test JVM; Gradle's 512 MB default runs out of heap.
tasks.withType<Test>().configureEach { if (name.contains("ScreenshotTest")) maxHeapSize = "2g" }
// Offline fixtures (PresentationPreviewActivity, PreviewFixtures) for the debug variant and the two baseline-profile
// variants, so macrobenchmarks can drive them against release-like code. The shipped release never gets them.
// The baseline-profile plugin points the two release-like variants at release's source sets, so a manifest under
// src/<variant>/ is ignored there: register it through the variant API instead (debug declares the activity itself).
androidComponents.onVariants { variant ->
    if (variant.name in setOf("debug", "nonMinifiedRelease", "benchmarkRelease")) variant.sources.kotlin?.addStaticSourceDirectory("src/previewFixtures/kotlin")
    if (variant.name in setOf("nonMinifiedRelease", "benchmarkRelease")) variant.sources.manifests.addStaticManifestFile("src/previewFixtures/AndroidManifest.xml")
}
dependencies {
    implementation(project(":core:model")); implementation(project(":core:session")); implementation(project(":core:ssh"))
    implementation(platform(libs.compose.bom))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.foundation:foundation")
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.process)
    implementation(libs.coroutines.android)
    implementation(libs.glance.appwidget)
    implementation(libs.glance.material3)
    implementation(libs.glance.preview)
    implementation(libs.glance.appwidget.preview)
    implementation(libs.work.runtime)
    implementation(libs.webkit)
    implementation(libs.okhttp)
    implementation(libs.profileinstaller)
    implementation(libs.window)
    baselineProfile(project(":baselineprofile"))
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation(libs.robolectric)
    testImplementation(libs.glance.appwidget.testing)
    testImplementation(libs.work.testing)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.mockwebserver)
    testImplementation(platform(libs.compose.bom))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
