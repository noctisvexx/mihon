plugins {
    alias(mihonx.plugins.android.library)
    alias(mihonx.plugins.spotless)

    alias(libs.plugins.metro)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "tachiyomi.source.js"
}

dependencies {
    implementation(projects.sourceApi)
    implementation(projects.core.common)

    implementation(libs.metro.runtime)

    implementation(libs.bundles.serialization)
    implementation(libs.jsoup)
    implementation(libs.okhttp.core)

    // QuickJS engine for running Venera-style JavaScript comic sources.
    implementation("io.github.dokar3:quickjs-kt:1.1.3")
}
