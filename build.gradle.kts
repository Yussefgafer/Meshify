import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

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

// Serializes test-task concurrency so that raising org.gradle.workers.max for
// compile parallelism cannot start more test JVMs at once than an 8 GB machine
// can hold. Two concurrent test tasks keeps test memory below the worker budget.
abstract class TestExecutionLimit : BuildService<BuildServiceParameters.None>

val testExecutionLimit =
    gradle.sharedServices.registerIfAbsent("testExecutionLimit", TestExecutionLimit::class) {
        maxParallelUsages.set(2)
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

    tasks.withType<Test>().configureEach {
        usesService(testExecutionLimit)
    }
}
