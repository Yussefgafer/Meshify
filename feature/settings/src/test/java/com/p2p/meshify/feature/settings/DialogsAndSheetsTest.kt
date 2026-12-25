package com.p2p.meshify.feature.settings

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.mockk.mockk
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The settings dialogs/sheets were removed: simple choices are now inline
 * controls. Shared popup coverage lives in
 * `core/ui/.../MeshifyKitDialogsTest.kt`. This file keeps the DeveloperScreen
 * regression tests that still belong to this feature.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class DialogsAndSheetsTest {
    @get:Rule val rule = createComposeRule()

    @Test fun `DeveloperScreen sections exist`() {
        val vm = DeveloperViewModel(
            io.mockk.mockk(relaxed=true),
            io.mockk.mockk(relaxed=true),
            io.mockk.mockk(relaxed=true)
        )
        rule.setContent { DxThemeSettings { DeveloperScreen(viewModel=vm, onBackClick={}) } }
        rule.onNodeWithText("Developer", substring=true).assertIsDisplayed()
        rule.onNodeWithText("MOCK DATA").assertIsDisplayed()
    }

    @Test fun `DeveloperScreen reset failure shows save-failed status`() {
        val vm = DeveloperViewModel(
            mockk(relaxed=true),
            mockk(relaxed=true),
            mockk(relaxed=true)
        )
        var resetInvoked = false
        rule.setContent {
            DxThemeSettings {
                DeveloperScreen(
                    viewModel = vm,
                    onBackClick = {},
                    onResetOnboardingClick = { resetInvoked = true; false }
                )
            }
        }
        rule.onNodeWithText("Reset Onboarding").performScrollTo().performClick()
        assert(resetInvoked) { "reset row must invoke the callback" }
        rule.onNodeWithText("Couldn't save setting. Try again.").assertIsDisplayed()
    }

    @Test fun `DeveloperScreen renders without crash`() {
        val vm = DeveloperViewModel(
            mockk(relaxed=true),
            mockk(relaxed=true),
            mockk(relaxed=true)
        )
        rule.setContent { DxThemeSettings { DeveloperScreen(viewModel=vm, onBackClick={}) } }
        rule.onNodeWithText("Developer", substring = true).assertIsDisplayed()
    }
}
