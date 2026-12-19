plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(27)
}

java {
    sourceCompatibility = JavaVersion.VERSION_26
    targetCompatibility = JavaVersion.VERSION_26
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_26)
    }
}

dependencies {
    // Shared domain interfaces so SettingsRepositoryFake can implement ISettingsRepository.
    implementation(project(":core:domain"))

    // Exposed on consumers' test classpaths via testImplementation(project(":core:testing")).
    api(libs.junit)
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.coroutines.test)
}
