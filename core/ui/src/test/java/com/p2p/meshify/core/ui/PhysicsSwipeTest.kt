package com.p2p.meshify.core.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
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

    @Test fun `RTL rightward swipe moves row right reveals actions and close resets it`() {
        var deleteInvoked = false
        setSwipeRowContent(LayoutDirection.Rtl) { deleteInvoked = true }
        val initialLeft = swipeRowTextLeft()

        dragRow(0.4f)

        assertTrue(
            "RTL rightward swipe should move the row right, left was $initialLeft now ${swipeRowTextLeft()}",
            swipeRowTextLeft() > initialLeft + 20f,
        )
        rule.onNodeWithContentDescription("Delete").assertIsDisplayed()
        val deleteRight =
            rule.onNodeWithContentDescription("Delete").fetchSemanticsNode().boundsInRoot.right
        assertTrue(
            "Delete should sit on the physical left of the swiped row in RTL, " +
                "delete right was $deleteRight row text left was ${swipeRowTextLeft()}",
            deleteRight < swipeRowTextLeft(),
        )
        rule.onNodeWithContentDescription("Delete").performClick()
        assertTrue("Delete should invoke onDelete in RTL", deleteInvoked)

        rule.onNodeWithContentDescription("Close").performClick()
        rule.waitForIdle()
        assertTrue(
            "Close should return the row to its resting position, left was $initialLeft now ${swipeRowTextLeft()}",
            kotlin.math.abs(swipeRowTextLeft() - initialLeft) < 2f,
        )
    }

    @Test fun `RTL leftward swipe at rest does not move the row`() {
        setSwipeRowContent(LayoutDirection.Rtl)
        val initialLeft = swipeRowTextLeft()

        dragRow(-0.4f)

        assertTrue(
            "RTL leftward swipe at rest should not move the row, left was $initialLeft now ${swipeRowTextLeft()}",
            kotlin.math.abs(swipeRowTextLeft() - initialLeft) < 2f,
        )
    }

    @Test fun `LTR leftward swipe moves row left and reveals delete`() {
        var deleteInvoked = false
        setSwipeRowContent(LayoutDirection.Ltr) { deleteInvoked = true }
        val initialLeft = swipeRowTextLeft()

        dragRow(-0.4f)

        assertTrue(
            "LTR leftward swipe should move the row left, left was $initialLeft now ${swipeRowTextLeft()}",
            swipeRowTextLeft() < initialLeft - 20f,
        )
        rule.onNodeWithContentDescription("Delete").performClick()
        assertTrue("Delete should invoke onDelete in LTR", deleteInvoked)
    }

    @Test fun `LTR rightward swipe at rest does not move the row`() {
        setSwipeRowContent(LayoutDirection.Ltr)
        val initialLeft = swipeRowTextLeft()

        dragRow(0.4f)

        assertTrue(
            "LTR rightward swipe at rest should not move the row, left was $initialLeft now ${swipeRowTextLeft()}",
            kotlin.math.abs(swipeRowTextLeft() - initialLeft) < 2f,
        )
    }

    // Semantics bounds (boundsInRoot and getUnclippedBoundsInRoot) are layout-only
    // and ignore graphicsLayer translationX, so the magnetic shift cannot be read
    // from them. Pointer hit testing does apply the layer transform, so this test
    // probes real tap targets: at progress 1 the 12px shift must make a point just
    // outside the resting bounds on the shifted side hit the neighbor, and a point
    // just outside on the opposite side must miss.
    @Test fun `RTL magnetic neighbor shifts right, LTR shifts left`() {
        val direction = mutableStateOf(LayoutDirection.Ltr)
        val progress = mutableStateOf(0f)
        val neighborClicked = mutableStateOf(false)
        rule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                DxTestTheme(dynamicColor = false) {
                    MagneticChatItem(index = 1, swipingIndex = 0, swipeProgress = progress.value) {
                        Box(
                            Modifier
                                .width(80.dp)
                                .height(48.dp)
                                .clickable { neighborClicked.value = true },
                        ) {
                            Text("Neighbor")
                        }
                    }
                }
            }
        }
        rule.onNodeWithText("Neighbor").assertIsDisplayed()

        // LTR: at progress 0 the neighbor rests at its layout bounds; progress 1
        // must shift it physically left, vacating the right strip.
        val ltrRestingBounds = neighborBounds()
        settleMagneticProgress(progress, 1f)
        assertTrue(
            "LTR magnetic neighbor should shift left into the strip left of $ltrRestingBounds",
            tapHitsNeighbor(ltrRestingBounds.left - 6f, ltrRestingBounds.center.y, neighborClicked),
        )
        assertTrue(
            "LTR magnetic neighbor should vacate the strip right of $ltrRestingBounds",
            !tapHitsNeighbor(ltrRestingBounds.right + 6f, ltrRestingBounds.center.y, neighborClicked),
        )
        settleMagneticProgress(progress, 0f)

        // RTL: after switching direction and settling at progress 0, progress 1
        // must shift the neighbor physically right, following the swiped row.
        rule.runOnIdle { direction.value = LayoutDirection.Rtl }
        rule.waitForIdle()
        val rtlRestingBounds = neighborBounds()
        settleMagneticProgress(progress, 1f)
        assertTrue(
            "RTL magnetic neighbor should shift right into the strip right of $rtlRestingBounds",
            tapHitsNeighbor(rtlRestingBounds.right + 6f, rtlRestingBounds.center.y, neighborClicked),
        )
        assertTrue(
            "RTL magnetic neighbor should vacate the strip left of $rtlRestingBounds",
            !tapHitsNeighbor(rtlRestingBounds.left - 6f, rtlRestingBounds.center.y, neighborClicked),
        )
    }

    private fun neighborBounds(): Rect =
        rule.onNodeWithText("Neighbor").fetchSemanticsNode().boundsInRoot

    private fun settleMagneticProgress(
        progress: MutableState<Float>,
        value: Float,
    ) {
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { progress.value = value }
        repeat(180) { rule.mainClock.advanceTimeByFrame() }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
    }

    private fun tapHitsNeighbor(
        x: Float,
        y: Float,
        neighborClicked: MutableState<Boolean>,
    ): Boolean {
        neighborClicked.value = false
        rule.onRoot().performTouchInput {
            down(Offset(x, y))
            up()
        }
        rule.waitForIdle()
        return neighborClicked.value
    }

    private fun setSwipeRowContent(
        layoutDirection: LayoutDirection,
        onDelete: () -> Unit = {},
    ) {
        rule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
                DxTestTheme(dynamicColor = false) {
                    PhysicsSwipeToDelete(
                        onDelete = onDelete,
                        position = ItemPosition.ONLY,
                        groupCornerRadius = 24.dp,
                    ) {
                        Box(Modifier.fillMaxWidth().height(56.dp)) {
                            Text("Swipe row")
                        }
                    }
                }
            }
        }
        rule.onNodeWithText("Swipe row").assertIsDisplayed()
    }

    private fun swipeRowTextLeft(): Float =
        rule.onNodeWithText("Swipe row").fetchSemanticsNode().boundsInRoot.left

    private fun dragRow(fractionOfScreenWidth: Float) {
        val rowCenterY = rule.onNodeWithText("Swipe row").fetchSemanticsNode().boundsInRoot.center.y
        rule.onRoot().performTouchInput {
            down(Offset(centerX, rowCenterY))
            val stepX = width * fractionOfScreenWidth / 20f
            repeat(20) { moveBy(Offset(stepX, 0f)) }
            up()
        }
        rule.waitForIdle()
    }
}
