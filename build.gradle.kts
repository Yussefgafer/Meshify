// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.androidx.room) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.hilt) apply false
}

// MockK 1.14.13 pulls byte-buddy 1.18.2, which cannot instrument JDK 27 classes.
val byteBuddyVersion = libs.versions.bytebuddy.get()

subprojects {
    configurations.configureEach {
        if (name.contains("Test", ignoreCase = true)) {
            resolutionStrategy {
                force("net.bytebuddy:byte-buddy:$byteBuddyVersion")
                force("net.bytebuddy:byte-buddy-agent:$byteBuddyVersion")
            }
        }
    }
}
