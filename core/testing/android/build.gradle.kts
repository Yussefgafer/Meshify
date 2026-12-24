plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.p2p.meshify.testing.android"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_26
        targetCompatibility = JavaVersion.VERSION_26
    }
}

kotlin {
    jvmToolchain(27)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_26)
    }
}

dependencies {
    api(libs.junit)
    api(libs.androidx.junit)
    api(libs.androidx.test.core)
    api(libs.androidx.test.runner)
    api(libs.androidx.test.uiautomator)
    implementation(project(":core:common"))
}
