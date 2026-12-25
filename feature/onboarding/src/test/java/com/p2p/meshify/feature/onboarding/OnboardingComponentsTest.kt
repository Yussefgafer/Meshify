package com.p2p.meshify.feature.onboarding

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OnboardingComponentsTest {
    @get:Rule val rule = createComposeRule()

    @Test fun `WelcomePage shows hub title`() {
        rule.setContent { DxTestThemeOb { WelcomePage() } }
        rule.onNode(hasText("Welcome", substring = true)).assertIsDisplayed()
    }

    @Test fun `PermissionsPage shows required and recommended groups with Grant`() {
        rule.setContent { DxTestThemeOb { PermissionsPage() } }
        rule.onNode(hasText("Required", substring = true, ignoreCase = true)).assertIsDisplayed()
        rule.onNode(hasText("Recommended", substring = true, ignoreCase = true)).assertIsDisplayed()
        rule.onAllNodesWithText("Grant").assertCountEquals(3)
    }

    @Test fun `SkipConfirmationDialog shows stay and leave`() {
        rule.setContent { DxTestThemeOb { SkipConfirmationDialog(onStayClick = {}, onLeaveClick = {}) } }
        rule.onNode(hasText("Stay", substring = true)).assertIsDisplayed()
        rule.onNode(hasText("Enter Anyway", substring = true)).assertIsDisplayed()
    }

    @Test fun `SkipConfirmationDialog leave invokes callback`() {
        var left = false
        rule.setContent { DxTestThemeOb { SkipConfirmationDialog(onStayClick = {}, onLeaveClick = { left = true }) } }
        rule.onNodeWithText("Enter Anyway").performClick()
        assertTrue(left)
    }

    @Test fun `WelcomeScreen has two pages with dots next and skip`() {
        val vm = WelcomeViewModel()
        rule.setContent {
            DxTestThemeOb {
                WelcomeScreen(viewModel = vm, onFinish = {})
            }
        }
        rule.onNodeWithContentDescription("Page 1 of 2").assertIsDisplayed()
        rule.onNodeWithContentDescription("Page 2 of 2").assertIsDisplayed()
        rule.onNodeWithText("Next").assertIsDisplayed()
        rule.onNodeWithText("Skip").assertIsDisplayed()
        rule.onNodeWithText("Intro").assertIsDisplayed()
    }

    @Test fun `WelcomeScreen next advances to permissions page`() {
        val vm = WelcomeViewModel()
        rule.setContent {
            DxTestThemeOb {
                WelcomeScreen(viewModel = vm, onFinish = {})
            }
        }
        rule.onNodeWithText("Next").performClick()
        rule.waitUntil(timeoutMillis = 5_000) {
            rule.onAllNodesWithText("Grant").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Permissions").assertIsDisplayed()
        rule.onAllNodesWithText("Grant").assertCountEquals(3)
    }

    @Test fun `WelcomeScreen tapping second dot opens permissions page`() {
        val vm = WelcomeViewModel()
        rule.setContent {
            DxTestThemeOb {
                WelcomeScreen(viewModel = vm, onFinish = {})
            }
        }
        rule.onNodeWithContentDescription("Page 2 of 2").performClick()
        rule.waitUntil(timeoutMillis = 5_000) {
            rule.onAllNodesWithText("Grant").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Permissions").assertIsDisplayed()
    }

    @Test fun `WelcomeScreen skip opens confirmation and leave finishes`() {
        val vm = WelcomeViewModel()
        var finished = false
        rule.setContent {
            DxTestThemeOb {
                WelcomeScreen(viewModel = vm, onFinish = { finished = true })
            }
        }
        rule.onNodeWithText("Skip").performClick()
        rule.onNodeWithText("Enter Anyway").assertIsDisplayed()
        rule.onNodeWithText("Enter Anyway").performClick()
        assertTrue(finished)
    }

    @Test fun `WelcomeScreen skip stay dismisses dialog without finishing`() {
        val vm = WelcomeViewModel()
        var finished = false
        rule.setContent {
            DxTestThemeOb {
                WelcomeScreen(viewModel = vm, onFinish = { finished = true })
            }
        }
        rule.onNodeWithText("Skip").performClick()
        rule.onNodeWithText("Stay").performClick()
        assertTrue(!finished)
    }

    @Test fun `RTL no crash WelcomePage`() {
        rule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                DxTestThemeOb { WelcomePage() }
            }
        }
        rule.onNode(hasText("Welcome", substring = true)).assertIsDisplayed()
    }
}
