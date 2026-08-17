// Top-level build file
plugins {
    alias(libs.plugins.android.application) apply false
    // AGP 9.0 ships built-in Kotlin support — the org.jetbrains.kotlin.android
    // plugin must NOT be applied (it is incompatible with the new DSL).
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.detekt) apply false
}

// Force a consistent version of JetBrains annotations across ALL configurations
// (buildscript + app module runtime). Previously this was scoped inside
// `buildscript {}` which only affected the build tooling classpath, not the
// app's compile/runtime classpath where the actual version conflict occurs.
subprojects {
    configurations.configureEach {
        resolutionStrategy {
            force("org.jetbrains:annotations:23.0.0")
        }
    }
}
