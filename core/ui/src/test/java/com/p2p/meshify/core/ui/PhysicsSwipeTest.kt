package com.p2p.meshify.core.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.ui.components.ItemPosition
import com.p2p.meshify.core.ui.components.MagneticChatItem
import com.p2p.meshify.core.ui.components.PhysicsSwipeToDelete
import com.p2p.meshify.core.ui.components.clampedSwipeCornerRadiusPx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhysicsSwipeTest {
    @get:Rule val rule = createComposeRule()

    @Test fun `PhysicsSwipe renders content`() {
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                PhysicsSwipeToDelete(onDelete = {}, position = ItemPosition.FIRST, groupCornerRadius = 24.dp) {
                    Text("Hello Swipe")
                }
            }
        }
        rule.onNodeWithText("Hello Swipe").assertIsDisplayed()
    }

    @Test fun `MagneticChatItem renders without swipe`() {
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                MagneticChatItem(index = 0, swipingIndex = -1, swipeProgress = 0f) {
                    Text("Magnetic")
                }
            }
        }
        rule.onNodeWithText("Magnetic").assertIsDisplayed()
    }

    @Test fun `only position thresholds no crash`() {
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                PhysicsSwipeToDelete(onDelete = {}, position = ItemPosition.ONLY, deleteEnabled = false) {
                    Text("Only")
                }
            }
        }
        rule.onNodeWithText("Only").assertIsDisplayed()
    }

    @Test fun `negative animated radius from spring overshoot is clamped to zero`() {
        // Exact undershoot from the crash report when a FIRST/ONLY row (28dp radius)
        // animates to MIDDLE (0 target) with the underdamped spring.
        val overshootPx = -2.8040512f
        val groupRadiusPx = 84f

        val clamped =
            clampedSwipeCornerRadiusPx(
                animatedRadiusPx = overshootPx,
                groupRadiusPx = groupRadiusPx,
                unlockProgress = 0f,
            )

        assertEquals(0f, clamped, 0f)
        assertTrue(clamped >= 0f)

        // Interpolated result that still lands below zero must also clamp.
        val clampedInterpolated =
            clampedSwipeCornerRadiusPx(
                animatedRadiusPx = -20f,
                groupRadiusPx = 10f,
                unlockProgress = 0.5f,
            )
        assertEquals(0f, clampedInterpolated, 0f)
    }

    @Test fun `positive animated radius is preserved by clamp helper`() {
        assertEquals(12f, clampedSwipeCornerRadiusPx(12f, 72f, 0f), 0f)
        assertEquals(42f, clampedSwipeCornerRadiusPx(12f, 72f, 0.5f), 0f)
        assertEquals(72f, clampedSwipeCornerRadiusPx(12f, 72f, 1f), 0f)
    }

    @Test fun `shape from overshooting radius does not throw on createOutline`() {
        val density = Density(1f)
        val topPx = clampedSwipeCornerRadiusPx(-2.8040512f, 84f, 0f)
        val bottomPx = clampedSwipeCornerRadiusPx(0f, 84f, 0f)
        val shape =
            with(density) {
                RoundedCornerShape(
                    topStart = topPx.toDp(),
                    topEnd = topPx.toDp(),
                    bottomEnd = bottomPx.toDp(),
                    bottomStart = bottomPx.toDp(),
                )
            }
        // This threw IllegalArgumentException before the clamp when top was negative.
        val outline = shape.createOutline(Size(100f, 100f), LayoutDirection.Ltr, density)
        assertNotNull(outline)
    }

    @Test fun `FIRST to MIDDLE under spring does not crash on corner radius`() {
        // Composable-level regression: switching FIRST -> MIDDLE retargets the
        // top corner from the group radius to 0, and the underdamped spring
        // overshoots below zero mid-animation. Recomposing through every frame
        // exercises the production clamp in PhysicsSwipeToDelete; without it
        // RoundedCornerShape throws on the negative radius.
        val position = mutableStateOf(ItemPosition.FIRST)
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                PhysicsSwipeToDelete(onDelete = {}, position = position.value, groupCornerRadius = 28.dp) {
                    Text("Row")
                }
            }
        }
        rule.onNodeWithText("Row").assertIsDisplayed()

        rule.mainClock.autoAdvance = false
        rule.runOnIdle { position.value = ItemPosition.MIDDLE }
        // Step frame by frame well past the spring settle window (~1s for
        // stiffness 400 / damping 0.6) so the overshoot lobe is recomposed.
        repeat(180) { rule.mainClock.advanceTimeByFrame() }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()

        rule.onNodeWithText("Row").assertIsDisplayed()
    }

    @Test fun `deleteEnabled false still shows content`() {
        rule.setContent {
            DxTestTheme(dynamicColor = false) {
                PhysicsSwipeToDelete(onDelete = {}, position = ItemPosition.LAST, deleteEnabled = false) {
                    Text("NoDelete")
                }
            }
        }
        rule.onNodeWithText("NoDelete").assertIsDisplayed()
    }
}
