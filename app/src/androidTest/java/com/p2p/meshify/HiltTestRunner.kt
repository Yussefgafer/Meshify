package com.p2p.meshify

import android.app.Application
import android.content.Context
import androidx.test.runner.AndroidJUnitRunner
import dagger.hilt.android.testing.HiltTestApplication

/**
 * Uses Hilt's test application instead of the production application for instrumentation.
 *
 * Production [MeshifyApp.onCreate] side effects (Tink registration, the application singleton,
 * and dependency startup) do not run under this runner; tests that need them must initialize
 * them explicitly.
 */
class HiltTestRunner : AndroidJUnitRunner() {
    override fun newApplication(
        cl: ClassLoader,
        appName: String,
        context: Context,
    ): Application = super.newApplication(
        cl,
        HiltTestApplication::class.java.name,
        context,
    )
}
