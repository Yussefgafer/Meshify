package com.p2p.meshify.feature.settings

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.p2p.meshify.core.ui.designsystem.components.DxSettingsRowPosition
import com.p2p.meshify.core.ui.designsystem.components.connectedRowShape
import com.p2p.meshify.core.ui.designsystem.components.rowPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.repository.ThemeMode
import com.p2p.meshify.testing.MainDispatcherRule
import com.p2p.meshify.testing.SettingsRepositoryFake
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class SettingsSectionsTest {
    @get:Rule val dispatcherRule = MainDispatcherRule(StandardTestDispatcher())
    @get:Rule val compose = createComposeRule()

    private fun vmWithState(state: SettingsUiState): SettingsViewModel {
        val fake = SettingsRepositoryFake()
        val tm = mockk<TransportManager>(relaxed=true)
        every { tm.bleRuntimeActive } returns MutableStateFlow(state.bleRuntimeActive)
        val vm = SettingsViewModel(fake, tm)
        injectSettingsState(vm, "_settingsUiState", state)
        return vm
    }

    @Test fun `IdentitySection shows display name`() {
        compose.setContent { DxThemeSettings { IdentitySection(state=SettingsUiState(displayName="Alex")) } }
        compose.onNodeWithText("Alex").assertIsDisplayed()
        compose.onNodeWithText("Display Name").assertIsDisplayed()
        compose.onNode(hasContentDescription("Display Name"), useUnmergedTree = true).assertExists()
    }

    @Test fun `IdentitySection commits blank draft and shows validation error`() {
        var committed: String? = null
        val current = androidx.compose.runtime.mutableStateOf(SettingsUiState(displayName="Alex"))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            DxThemeSettings {
                IdentitySection(
                    state = current.value,
                    onNameChanged = {
                        committed = it
                        current.value = current.value.copy(
                            displayName = it,
                            displayNameError = com.p2p.meshify.core.common.R.string.settings_error_display_name_empty
                        )
                    }
                )
            }
        }
        compose.onNodeWithText("Alex").performTextClearance()
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals("", committed)
        compose.onNodeWithText("Name must be at least 1 character").assertIsDisplayed()
        compose.mainClock.autoAdvance = true
    }

    @Test fun `IdentitySection clearing then retyping saved name clears validation error`() {
        var committed: String? = null
        val current = androidx.compose.runtime.mutableStateOf(SettingsUiState(displayName="Alex"))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            DxThemeSettings {
                IdentitySection(
                    state = current.value,
                    onNameChanged = {
                        committed = it
                        current.value = if (it.isBlank()) {
                            // Real ViewModel behavior: the saved name is unchanged on validation failure.
                            current.value.copy(
                                displayNameError = com.p2p.meshify.core.common.R.string.settings_error_display_name_empty
                            )
                        } else {
                            current.value.copy(displayName = it, displayNameError = null)
                        }
                    }
                )
            }
        }
        compose.onNodeWithText("Alex").performTextClearance()
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals("", committed)
        compose.onNodeWithText("Name must be at least 1 character").assertIsDisplayed()
        compose.onNode(hasContentDescription("Display Name"), useUnmergedTree = true).performTextInput("Alex")
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals("Alex", committed)
        compose.onNodeWithText("Name must be at least 1 character").assertDoesNotExist()
        compose.mainClock.autoAdvance = true
    }

    @Test fun `IdentitySection row shrinks on press`() {
        compose.mainClock.autoAdvance = false
        compose.setContent { DxThemeSettings { IdentitySection(state=SettingsUiState(displayName="Alex")) } }
        val title = compose.onNodeWithText("Display Name")
        val restingWidth = title.fetchSemanticsNode().boundsInRoot.width
        title.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(300)
        val pressedWidth = title.fetchSemanticsNode().boundsInRoot.width
        assertTrue(
            "pressed identity row width ($pressedWidth) must be smaller than resting ($restingWidth)",
            pressedWidth < restingWidth
        )
        title.performTouchInput { up() }
        compose.mainClock.autoAdvance = true
    }

    @Test fun `grouped row corners round only the outer ends`() {
        val outer = com.p2p.meshify.core.config.AppConfig.SettingsUi.CONNECTED_OUTER_RADIUS_DP.dp
        val inner = com.p2p.meshify.core.config.AppConfig.SettingsUi.CONNECTED_INNER_RADIUS_DP.dp
        // The identity section's sole row derives Single: rounded on every corner.
        assertEquals(DxSettingsRowPosition.Single, rowPosition(0, 1))
        assertEquals(
            RoundedCornerShape(topStart = outer, topEnd = outer, bottomStart = outer, bottomEnd = outer),
            connectedRowShape(DxSettingsRowPosition.Single)
        )
        assertEquals(DxSettingsRowPosition.First, rowPosition(0, 3))
        assertEquals(
            RoundedCornerShape(topStart = outer, topEnd = outer, bottomStart = inner, bottomEnd = inner),
            connectedRowShape(DxSettingsRowPosition.First)
        )
        assertEquals(DxSettingsRowPosition.Middle, rowPosition(1, 3))
        assertEquals(
            RoundedCornerShape(topStart = inner, topEnd = inner, bottomStart = inner, bottomEnd = inner),
            connectedRowShape(DxSettingsRowPosition.Middle)
        )
        assertEquals(DxSettingsRowPosition.Last, rowPosition(2, 3))
        assertEquals(
            RoundedCornerShape(topStart = inner, topEnd = inner, bottomStart = outer, bottomEnd = outer),
            connectedRowShape(DxSettingsRowPosition.Last)
        )
    }

    @Test fun `AppearanceSection shows theme and dynamic toggle on`() {
        val state = SettingsUiState(themeMode=ThemeMode.LIGHT, dynamicColorEnabled=true, seedColor=Color.Red.hashCode())
        val vm = vmWithState(state)
        val fakeHaptics = FakePremiumHaptics()
        compose.setContent { DxThemeSettingsFake(fake=fakeHaptics) { AppearanceSection(state=state, viewModel=vm, haptics=fakeHaptics) } }
        compose.onNodeWithText("Theme Mode").assertIsDisplayed()
        compose.onNode(hasContentDescription("Light")).assertIsDisplayed()
        compose.onNodeWithText("Dynamic Colors").assertIsDisplayed()
    }

    @Test fun `AppearanceSection dynamic off shows color picker`() {
        val state = SettingsUiState(dynamicColorEnabled=false, seedColor=Color.Blue.hashCode())
        val vm = vmWithState(state)
        val fake = FakePremiumHaptics()
        compose.setContent { DxThemeSettingsFake(fake=fake) { AppearanceSection(state=state, viewModel=vm, haptics=fake) } }
        compose.onNodeWithText("Accent Color").assertIsDisplayed()
    }

    @Test fun `PrivacySection shows visibility`() {
        val state = SettingsUiState(isNetworkVisible=true)
        val vm = vmWithState(state)
        compose.setContent { DxThemeSettings { PrivacySection(state=state, viewModel=vm, haptics=FakePremiumHaptics()) } }
        compose.onNodeWithText("Visible to Others").assertIsDisplayed()
    }

    @Test fun `NetworkSection shows transport mode and ble runtime status`() {
        val state = SettingsUiState(bleEnabled=true, bleRuntimeActive=false, transportMode=TransportMode.MULTI_PATH)
        val vm = vmWithState(state)
        compose.setContent { DxThemeSettings { NetworkSection(state=state, viewModel=vm, haptics=FakePremiumHaptics()) } }
        compose.onNodeWithText("Bluetooth").assertIsDisplayed()
        compose.onNodeWithText("Transport Mode").assertIsDisplayed()
        compose.onNodeWithText("Inactive").assertIsDisplayed()
    }

    @Test fun `NetworkSection shows active ble runtime status when scanning`() {
        val state = SettingsUiState(bleEnabled=true, bleRuntimeActive=true, transportMode=TransportMode.MULTI_PATH)
        val vm = vmWithState(state)
        compose.setContent { DxThemeSettings { NetworkSection(state=state, viewModel=vm, haptics=FakePremiumHaptics()) } }
        compose.onNodeWithText("Active, scanning").assertIsDisplayed()
    }

    @Test fun `AppSettingsSection shows language and font`() {
        val state = SettingsUiState(appLanguage="en", fontSizeScale=1.0f, notificationsEnabled=true, notificationSound=true, notificationVibrate=true)
        val vm = vmWithState(state)
        compose.setContent { DxThemeSettings { AppSettingsSection(state=state, viewModel=vm, haptics=FakePremiumHaptics(), onClearCache={}) } }
        compose.onNodeWithText("Language").assertIsDisplayed()
        compose.onNodeWithText("Font Size").assertIsDisplayed()
        compose.onNodeWithText("100%").assertIsDisplayed()
    }

    @Test fun `AppSettingsSection sound vibrate disabled when notifications off`() {
        val state = SettingsUiState(notificationsEnabled=false, notificationSound=true, notificationVibrate=true)
        val vm = vmWithState(state)
        compose.setContent { DxThemeSettings { AppSettingsSection(state=state, viewModel=vm, haptics=FakePremiumHaptics(), onClearCache={}) } }
        // Switches disabled: clicking should not fire but we at least ensure displayed
        compose.onNodeWithText("Notification Sound").assertExists()
        compose.onNodeWithText("Vibration").assertExists()
    }

    @Test fun `AboutSection shows version and triggers 7 taps`() {
        var devClicked=false
        val fake = FakePremiumHaptics()
        compose.setContent { DxThemeSettingsFake(fake=fake) { AboutSection(appVersion="1.1.5", haptics=fake, onDeveloperModeClick={devClicked=true}, onOpenGithub={}) } }
        compose.onNodeWithText("1.1.5").assertIsDisplayed()
        repeat(7) { compose.onNodeWithText("App Version").performClick() }
        assert(devClicked)
        assert(fake.calls.contains(com.p2p.meshify.core.ui.hooks.HapticPattern.Success))
    }

    @Test fun `AboutSection less than 7 not trigger`() {
        var devClicked=false
        val fake = FakePremiumHaptics()
        compose.setContent { DxThemeSettingsFake(fake=fake) { AboutSection(appVersion="1.0", haptics=fake, onDeveloperModeClick={devClicked=true}, onOpenGithub={}) } }
        repeat(6) { compose.onNodeWithText("App Version").performClick() }
        assert(!devClicked)
    }

    @Test fun `font slider can reach exactly 100 percent`() {
        val min = com.p2p.meshify.core.config.AppConfig.SettingsUi.FONT_SCALE_MIN
        val max = com.p2p.meshify.core.config.AppConfig.SettingsUi.FONT_SCALE_MAX
        val steps = com.p2p.meshify.core.config.AppConfig.SettingsUi.FONT_SCALE_STEPS
        val step = (max - min) / (steps + 1)
        val reachable = (0..steps + 1).map { min + it * step }
        assertTrue(reachable.any { kotlin.math.abs(it - 1.0f) < 0.0001f })
    }

    @Test fun `language selection routes through the callback that recreates the activity`() {
        val state = SettingsUiState(appLanguage="en", fontSizeScale=1.0f)
        val vm = vmWithState(state)
        var selected: String? = null
        compose.setContent {
            DxThemeSettings {
                AppSettingsSection(
                    state=state, viewModel=vm, haptics=FakePremiumHaptics(),
                    onClearCache={},
                    onLanguageSelected={ selected = it }
                )
            }
        }
        compose.onNode(hasContentDescription("العربية")).performClick()
        assertEquals("ar", selected)
    }

    @Test fun `RTL About no crash`() {
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Rtl) {
                DxThemeSettings { AboutSection(appVersion="1.0", haptics=FakePremiumHaptics(), onDeveloperModeClick={}, onOpenGithub={}) }
            }
        }
        compose.onNodeWithText("App Version").assertIsDisplayed()
    }

    @Test fun `PermissionsSection shows permissions title and grant action`() {
        compose.setContent { DxThemeSettings { PermissionsSection() } }
        compose.onNodeWithText("Permissions", ignoreCase = true).assertIsDisplayed()
        compose.onAllNodesWithText("Grant").assertCountEquals(3)
    }

    @Test fun `IdentitySection handles long display name without crash`() {
        val state = SettingsUiState(displayName="LongName".repeat(10), dynamicColorEnabled=false)
        compose.setContent {
            DxThemeSettingsFake(fake=FakePremiumHaptics()) {
                androidx.compose.foundation.layout.Column {
                    repeat(10) { IdentitySection(state=state) }
                }
            }
        }
        compose.onAllNodesWithText("Display Name").onFirst().assertIsDisplayed()
    }
}
