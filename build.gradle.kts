// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    // from your version catalog
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false

    // Firebase / Google Services plugin (root only; not applied here)
    id("com.google.gms.google-services") version "4.4.4" apply false
}

// (optional) keep a clean task around
tasks.register<Delete>("clean") {
    delete(rootProject.buildDir)
}