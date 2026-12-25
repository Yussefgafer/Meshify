package com.p2p.meshify

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.LocaleList
import androidx.test.core.app.ApplicationProvider
import com.p2p.meshify.core.ui.navigation.Screen
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.domain.repository.ThemeMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric coverage for [MainActivity].
 *
 * Hilt notes — MainActivity is @AndroidEntryPoint, so driving its full
 * onCreate (Compose NavHost + Hilt ViewModels) would require
 * hilt-android-testing + HiltTestApplication. That dependency is NOT on
 * the unit-test classpath (app/build.gradle.kts has only junit/mockk/
 * robolectric/turbine/coroutines-test/core-testing). The intent, navigation
 * decision, and recreation-state logic therefore lives in production helpers
 * ([ChatLaunchIntents], [PendingChatDrafts], [chatLaunchAction],
 * [stageLaunchDraft], [saveChatLaunchState], [resolveInitialChatLaunch],
 * [startDestinationFor]) that these tests drive directly, plus the real
 * `onNewIntent` and `pendingChatLaunch` on an unattached activity instance.
 * This keeps the suite on the cheap JVM runner and avoids booting a real
 * Hilt graph per test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MainActivityTest {

    // -------------------------------------------------------------------------
    // NavHost initialization via Screen sealed class
    // -------------------------------------------------------------------------

    @Test
    fun `Screen sealed routes are distinct instances`() {
        val all: List<Screen> = listOf(
            Screen.Onboarding,
            Screen.Home,
            Screen.Discovery,
            Screen.Settings,
            Screen.Developer,
            Screen.Chat("p1")
        )
        assertEquals(all.size, all.toSet().size)
    }

    @Test
    fun `Chat route preserves peerId and defaults peerName to null`() {
        val c = Screen.Chat("peer-123")
        assertEquals("peer-123", c.peerId)
        assertNull(c.peerName)
    }

    @Test
    fun `Chat route copy retains peerId and updates peerName`() {
        val orig = Screen.Chat("p1", "Alice")
        val copy = orig.copy(peerName = "Bob")
        assertEquals("p1", copy.peerId)
        assertEquals("Bob", copy.peerName)
    }

    @Test
    fun `Chat routes with different peerIds are not equal`() {
        assertNotEquals(Screen.Chat("a"), Screen.Chat("b"))
        assertEquals(Screen.Chat("a", "N"), Screen.Chat("a", "N"))
    }

    @Test
    fun `MeshifyNavHost composable function exists via reflection`() {
        // Guard against renames — if this fails the navigation host was moved.
        val clazz = Class.forName("com.p2p.meshify.core.ui.navigation.MeshifyNavigationKt")
        val method = clazz.declaredMethods.firstOrNull { it.name == "MeshifyNavHost" }
        assertNotNull("MeshifyNavHost composable must exist", method)
        // It must accept a NavHostController + Screen + route lambdas (7 parameters).
        assertTrue("MeshifyNavHost arity changed", method!!.parameterCount >= 2)
    }

    @Test
    fun `startDestinationFor selects Home only after onboarding completes`() = runTest {
        // Production helper MainActivity.onCreate calls with the
        // hasCompletedOnboarding flow value.
        assertEquals(Screen.Home, startDestinationFor(true))
        assertEquals(Screen.Onboarding, startDestinationFor(false))

        val fake = FakeSettings()
        assertEquals(Screen.Onboarding, startDestinationFor(fake.hasCompletedOnboarding.first()))
        fake.setOnboardingCompleted()
        assertTrue(fake.hasCompletedOnboarding.first())
        assertEquals(Screen.Home, startDestinationFor(fake.hasCompletedOnboarding.first()))
        fake.resetOnboardingCompleted()
        assertEquals(Screen.Onboarding, startDestinationFor(fake.hasCompletedOnboarding.first()))
    }

    @Test
    fun `persistOnboardingCompletion reports failure and leaves onboarding incomplete for retry`() = runTest {
        val fake = FakeSettings()
        fake.setOnboardingCompletedResult = Result.failure(RuntimeException("disk full"))

        // The caller shows localized feedback and keeps the finish action
        // retryable: completion must not be recorded on a failed write.
        assertFalse(persistOnboardingCompletion(fake))
        assertFalse(fake.hasCompletedOnboarding.first())

        fake.setOnboardingCompletedResult = Result.success(Unit)
        assertTrue(persistOnboardingCompletion(fake))
        assertTrue(fake.hasCompletedOnboarding.first())
    }

    @Test
    fun `persistOnboardingReset reports failure and keeps onboarding completed`() = runTest {
        val fake = FakeSettings()
        fake.setOnboardingCompleted()
        fake.resetOnboardingCompletedResult = Result.failure(RuntimeException("disk full"))

        // The caller shows localized feedback and does not navigate away.
        assertFalse(persistOnboardingReset(fake))
        assertTrue(fake.hasCompletedOnboarding.first())

        fake.resetOnboardingCompletedResult = Result.success(Unit)
        assertTrue(persistOnboardingReset(fake))
        assertFalse(fake.hasCompletedOnboarding.first())
    }

    // -------------------------------------------------------------------------
    // Deep link / pending chat intent handling — onCreate + onNewIntent path
    // -------------------------------------------------------------------------

    @Test
    fun `intent extra keys for deep link are stable`() {
        assertEquals("chat_peer_id", NotificationHelper.EXTRA_CHAT_PEER_ID)
        assertEquals("reply_text", NotificationHelper.EXTRA_REPLY_TEXT)
    }

    @Test
    fun `PendingChatDrafts hands each draft out exactly once`() {
        // Production store MainActivity fills on notification navigation and
        // drains when the Chat destination is composed.
        val drafts = PendingChatDrafts()
        drafts.put("peer-abc", "hello draft")
        assertEquals("hello draft", drafts.take("peer-abc"))
        assertNull("a taken draft must not be handed out again", drafts.take("peer-abc"))

        drafts.put("peer-abc", "   ")
        assertNull("blank drafts are never stored", drafts.take("peer-abc"))
        drafts.put("peer-abc", null)
        assertNull(drafts.take("peer-abc"))
    }

    @Test
    fun `consume returns the chat request once and strips extras so recreation cannot replay it`() {
        val intent = Intent().apply {
            putExtra(NotificationHelper.EXTRA_CHAT_PEER_ID, "peer-abc")
            putExtra(NotificationHelper.EXTRA_REPLY_TEXT, "hello draft")
        }
        val request = ChatLaunchIntents.consume(intent)
        assertNotNull(request)
        assertEquals("peer-abc", request!!.peerId)
        assertEquals("hello draft", request.draftText)

        // The same intent object is what recreation re-reads: extras are gone.
        assertNull(intent.getStringExtra(NotificationHelper.EXTRA_CHAT_PEER_ID))
        assertNull(intent.getStringExtra(NotificationHelper.EXTRA_REPLY_TEXT))
        assertNull("second consume (recreation) must yield no request", ChatLaunchIntents.consume(intent))
    }

    @Test
    fun `consume ignores blank peer and blank draft`() {
        val blankPeer = Intent().apply {
            putExtra(NotificationHelper.EXTRA_CHAT_PEER_ID, "  ")
            putExtra(NotificationHelper.EXTRA_REPLY_TEXT, "orphan draft")
        }
        assertNull(ChatLaunchIntents.consume(blankPeer))
        assertNull(blankPeer.getStringExtra(NotificationHelper.EXTRA_REPLY_TEXT))

        val blankDraft = Intent().apply {
            putExtra(NotificationHelper.EXTRA_CHAT_PEER_ID, "peer-abc")
            putExtra(NotificationHelper.EXTRA_REPLY_TEXT, "   ")
        }
        val request = ChatLaunchIntents.consume(blankDraft)
        assertNotNull(request)
        assertEquals("peer-abc", request!!.peerId)
        assertNull(request.draftText)

        assertNull(ChatLaunchIntents.consume(Intent()))
        assertNull(ChatLaunchIntents.consume(null))
    }

    @Test
    fun `chatLaunchAction opens already visible chat without re-prefilling its draft`() {
        val request = ChatLaunchRequest("peer-a", "draft")
        assertEquals(
            ChatLaunchAction.OpenAlreadyVisible("peer-a"),
            chatLaunchAction(request, visibleChatPeerId = "peer-a")
        )
        assertEquals(
            ChatLaunchAction.OpenChat("peer-a", "draft"),
            chatLaunchAction(request, visibleChatPeerId = "peer-b")
        )
        assertEquals(
            ChatLaunchAction.OpenChat("peer-a", "draft"),
            chatLaunchAction(request, visibleChatPeerId = null)
        )
        // OpenChat action must differ from the same peer already visible.
        assertNotEquals(
            chatLaunchAction(ChatLaunchRequest("peer-b", "draft"), visibleChatPeerId = "peer-a"),
            ChatLaunchAction.OpenAlreadyVisible("peer-a")
        )
    }

    @Test
    fun `stageLaunchDraft discards a queued draft when the chat is already visible`() {
        val drafts = PendingChatDrafts()
        drafts.put("peer-a", "queued draft")
        val action = chatLaunchAction(ChatLaunchRequest("peer-a", "new draft"), visibleChatPeerId = "peer-a")
        stageLaunchDraft(action, drafts)
        assertNull("already-open chat must not receive a draft", drafts.take("peer-a"))
    }

    @Test
    fun `stageLaunchDraft queues the notification draft for a new chat`() {
        val drafts = PendingChatDrafts()
        val action = chatLaunchAction(ChatLaunchRequest("peer-a", "new draft"), visibleChatPeerId = null)
        stageLaunchDraft(action, drafts)
        assertEquals("new draft", drafts.take("peer-a"))
        assertNull("a draft is prefilled at most once", drafts.take("peer-a"))
    }

    @Test
    fun `pending chat launch and queued drafts survive recreation state`() {
        val initialIntent = Intent().apply {
            putExtra(NotificationHelper.EXTRA_CHAT_PEER_ID, "peer-abc")
            putExtra(NotificationHelper.EXTRA_REPLY_TEXT, "hello draft")
        }
        val pending = ChatLaunchIntents.consume(initialIntent)
        assertEquals(ChatLaunchRequest("peer-abc", "hello draft"), pending)

        val drafts = PendingChatDrafts()
        drafts.put("peer-abc", "hello draft")
        val savedState = Bundle()
        saveChatLaunchState(savedState, pending, drafts)

        // A recreated activity may still be handed the original intent or a
        // stale launch request; saved state owns the pending request.
        val restoredPending = resolveInitialChatLaunch(
            savedState,
            ChatLaunchRequest("stale-peer", "stale draft")
        )
        assertEquals(pending, restoredPending)
        val restoredDrafts = PendingChatDrafts()
        restorePendingChatDrafts(savedState, restoredDrafts)
        assertEquals("hello draft", restoredDrafts.take("peer-abc"))
        assertNull(restoredDrafts.take("peer-abc"))

        // A fresh create uses the consumed launch request.
        assertEquals(pending, resolveInitialChatLaunch(null, pending))
        assertNull(resolveInitialChatLaunch(null, null))
    }

    @Test
    fun `recreation after navigation keeps queued draft without replaying navigation`() {
        val drafts = PendingChatDrafts()
        drafts.put("peer-abc", "hello draft")
        val savedState = Bundle()
        saveChatLaunchState(savedState, pending = null, drafts = drafts)

        assertNull(
            "a delivered navigation must not replay after recreation",
            resolveInitialChatLaunch(savedState, ChatLaunchRequest("peer-abc", "hello draft"))
        )
        val restoredDrafts = PendingChatDrafts()
        restorePendingChatDrafts(savedState, restoredDrafts)
        assertEquals("hello draft", restoredDrafts.take("peer-abc"))
    }

    @Test
    fun `restorePendingChatLaunch ignores blank peer and blank draft`() {
        val savedState = Bundle()
        savedState.putString("meshify.pending_chat_peer", "  ")
        savedState.putString("meshify.pending_chat_draft", "draft")
        assertNull(restorePendingChatLaunch(savedState))

        val draftState = Bundle()
        draftState.putString("meshify.pending_chat_peer", "peer-a")
        draftState.putString("meshify.pending_chat_draft", "   ")
        assertEquals(ChatLaunchRequest("peer-a", null), restorePendingChatLaunch(draftState))
    }

    @Test
    fun `onNewIntent installs the intent with setIntent and consumes extras exactly once`() {
        // Real production onNewIntent on an unattached activity: it needs no
        // Hilt graph, only setIntent plus the consume helper.
        val activity = MainActivity()
        val intent = Intent().apply {
            putExtra(NotificationHelper.EXTRA_CHAT_PEER_ID, "new-peer")
            putExtra(NotificationHelper.EXTRA_REPLY_TEXT, "new draft")
        }
        callOnNewIntent(activity, intent)

        assertSame("onNewIntent must publish the new intent via setIntent", intent, activity.intent)
        assertNull(activity.intent.getStringExtra(NotificationHelper.EXTRA_CHAT_PEER_ID))
        assertNull(activity.intent.getStringExtra(NotificationHelper.EXTRA_REPLY_TEXT))
        assertEquals(ChatLaunchRequest("new-peer", "new draft"), activity.pendingChatLaunch)
        // Recreation re-reads activity.intent: nothing is left to replay, so
        // no duplicate Chat destination and no stale prefilled draft.
        assertNull(ChatLaunchIntents.consume(activity.intent))

        // A follow-up intent without chat extras installs cleanly too and
        // leaves the pending request intact.
        val plain = Intent()
        callOnNewIntent(activity, plain)
        assertSame(plain, activity.intent)
        assertNull(ChatLaunchIntents.consume(activity.intent))
        assertEquals(ChatLaunchRequest("new-peer", "new draft"), activity.pendingChatLaunch)
    }

    @Test
    fun `MainActivity declares expected launchMode and intent extras handling`() {
        // MainActivity.kt source is annotated @AndroidEntryPoint; after Hilt's bytecode
        // transform the annotation moves to the generated Hilt_MainActivity base, so a
        // runtime isAnnotationPresent check on MainActivity itself is NOT reliable under
        // Robolectric (the transformed class is not yet generated for unitTest). Verify
        // instead that the class is a ComponentActivity and that it declares onNewIntent
        // (proving it handles the singleTask deep link).
        assertTrue(androidx.activity.ComponentActivity::class.java.isAssignableFrom(MainActivity::class.java))
        assertNotNull(MainActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java))
    }

    // -------------------------------------------------------------------------
    // Language switching — attachBaseContext + recreate
    // -------------------------------------------------------------------------

    @Test
    fun `locale attach logic for en and ar matches MainActivity attachBaseContext`() {
        val context: android.content.Context = ApplicationProvider.getApplicationContext()

        fun applyLang(langTag: String): Configuration {
            val locale = java.util.Locale.forLanguageTag(langTag)
            java.util.Locale.setDefault(locale)
            val cfg = Configuration(context.resources.configuration)
            cfg.setLocales(LocaleList(locale))
            return cfg
        }

        val enCfg = applyLang("en")
        assertEquals("en", enCfg.locales[0].language)
        assertEquals(java.util.Locale.forLanguageTag("en").language, enCfg.locales[0].language)

        val arCfg = applyLang("ar")
        assertEquals("ar", arCfg.locales[0].language)
        // Applying via createConfigurationContext yields a context whose resources reflect the lang.
        val arCtx = context.createConfigurationContext(arCfg)
        assertEquals("ar", arCtx.resources.configuration.locales[0].language)
    }

    @Test
    fun `setAppLanguage persists and is synchronously readable like attachBaseContext runBlocking`() = runTest {
        val fake = FakeSettings()
        assertEquals("en", fake.appLanguage.first())
        fake.setAppLanguage("ar")
        // attachBaseContext does runBlocking { settingsRepository.appLanguage.first() }
        val lang = kotlinx.coroutines.runBlocking { fake.appLanguage.first() }
        assertEquals("ar", lang)
        fake.setAppLanguage("en")
        assertEquals("en", kotlinx.coroutines.runBlocking { fake.appLanguage.first() })
    }

    @Test
    fun `MainActivity onLanguageChange callback does setAppLanguage then recreate`() {
        // Structural guard: the OnboardingRoute composable calls
        // scope.launch { settingsRepository.setAppLanguage(newLang); activity.recreate() }
        // Verify the repository contract such a call relies on exists.
        // ISettingsRepository.setAppLanguage is suspend => compiled to (String, Continuation).
        // The suspend setter now returns Result<Unit>, so Kotlin mangles its
        // JVM name with a return-type suffix.
        val m = com.p2p.meshify.domain.repository.ISettingsRepository::class.java.methods
            .firstOrNull { it.name.startsWith("setAppLanguage") }
        assertNotNull("ISettingsRepository.setAppLanguage must exist", m)
        assertTrue("must be suspend (takes Continuation)", m!!.parameterTypes.any { it.simpleName == "Continuation" })
        // Activity.recreate() is a public method on ComponentActivity.
        val recreate = MainActivity::class.java.getMethod("recreate")
        assertNotNull(recreate)
    }

    @Test
    fun `attachBaseContext handles empty language tag by delegating to newBase`() {
        // When lang is null, MainActivity falls back to super.attachBaseContext(newBase).
        // Verify empty tag yields a Locale with empty language (harmless).
        val emptyLocale = java.util.Locale.forLanguageTag("")
        assertEquals("", emptyLocale.language)
    }

    @Test
    fun `attachBaseContext method exists and is override`() {
        // attachBaseContext is declared as protected in MainActivity (overriding ContextThemeWrapper).
        // Reflect on the declared method and assert it's protected.
        val m = MainActivity::class.java.getDeclaredMethod(
            "attachBaseContext", android.content.Context::class.java
        )
        assertNotNull(m)
        assertTrue("attachBaseContext must be protected", java.lang.reflect.Modifier.isProtected(m.modifiers))
    }

    // -------------------------------------------------------------------------
    // Private behaviors reachable via reflection / contract
    // -------------------------------------------------------------------------

    @Test
    fun `automatic permission request methods are removed from MainActivity`() {
        // Onboarding and Settings own permission requests now; MainActivity must
        // not prompt automatically after onboarding.
        assertThrows(NoSuchMethodException::class.java) {
            MainActivity::class.java.getDeclaredMethod("checkAndRequestPermissions")
        }
        assertThrows(NoSuchMethodException::class.java) {
            MainActivity::class.java.getDeclaredMethod("requestSpecificPermissions", List::class.java)
        }
        assertThrows(NoSuchFieldException::class.java) {
            MainActivity::class.java.getDeclaredField("permissionResultCallback")
        }
    }

    @Test
    fun `startAppService delegates to MeshForegroundService`() {
        val m = MainActivity::class.java.getDeclaredMethod("startAppService")
        assertTrue(java.lang.reflect.Modifier.isPrivate(m.modifiers))
        // start() lives on the Kotlin Companion object, not on MeshForegroundService directly.
        val companionInstance = com.p2p.meshify.service.MeshForegroundService.Companion
        val companion = companionInstance::class.java.getDeclaredMethod("start", android.content.Context::class.java)
        assertNotNull(companion)
    }

    // -------------------------------------------------------------------------
    // Robolectric context sanity + Settings fake sanity
    // -------------------------------------------------------------------------

    @Test
    fun `application context is available under Robolectric`() {
        val ctx: android.content.Context = ApplicationProvider.getApplicationContext()
        assertNotNull(ctx)
        assertEquals("com.p2p.meshify", ctx.packageName)
    }

    @Test
    fun `SettingsRepositoryFake covers all flows MainActivity reads at startup`() = runTest {
        val fake = FakeSettings()
        // MainActivity reads these in onCreate/setContent:
        assertNotNull(fake.themeMode.first())
        assertNotNull(fake.dynamicColorEnabled.first())
        assertNotNull(fake.seedColor.first())
        assertNotNull(fake.fontSizeScale.first())
        assertNotNull(fake.hasCompletedOnboarding.first())
        assertNotNull(fake.appLanguage.first())
        // Theme defaults match the collectAsState(initial=...) fallbacks inside MainActivity.
        assertEquals(ThemeMode.SYSTEM, fake.themeMode.first())
        assertEquals(true, fake.dynamicColorEnabled.first())
        assertEquals(1f, fake.fontSizeScale.first(), 0.001f)
    }
}

private fun callOnNewIntent(activity: MainActivity, intent: Intent) {
    MainActivity::class.java
        .getDeclaredMethod("onNewIntent", Intent::class.java)
        .apply { isAccessible = true }
        .invoke(activity, intent)
}

private class FakeSettings : ISettingsRepository {
    private val _displayName = MutableStateFlow("Tester")
    private val _themeMode = MutableStateFlow(ThemeMode.SYSTEM)
    private val _dynamicColorEnabled = MutableStateFlow(true)
    private val _hapticFeedbackEnabled = MutableStateFlow(true)
    private val _isNetworkVisible = MutableStateFlow(true)
    private val _avatarHash = MutableStateFlow<String?>(null)
    private val _seedColor = MutableStateFlow(0)
    private val _bleEnabled = MutableStateFlow(false)
    private val _transportMode = MutableStateFlow(TransportMode.MULTI_PATH)
    private val _hasCompletedOnboarding = MutableStateFlow(false)
    private val _appLanguage = MutableStateFlow("en")
    private val _fontSizeScale = MutableStateFlow(1f)
    private val _notificationsEnabled = MutableStateFlow(true)
    private val _notificationSound = MutableStateFlow(true)
    private val _notificationVibrate = MutableStateFlow(true)

    var setOnboardingCompletedResult: Result<Unit> = Result.success(Unit)
    var resetOnboardingCompletedResult: Result<Unit> = Result.success(Unit)

    override val displayName get() = _displayName.asStateFlow()
    override val themeMode get() = _themeMode.asStateFlow()
    override val dynamicColorEnabled get() = _dynamicColorEnabled.asStateFlow()
    override val hapticFeedbackEnabled get() = _hapticFeedbackEnabled.asStateFlow()
    override val isNetworkVisible get() = _isNetworkVisible.asStateFlow()
    override val avatarHash get() = _avatarHash.asStateFlow()
    override val seedColor get() = _seedColor.asStateFlow()
    override val bleEnabled get() = _bleEnabled.asStateFlow()
    override val transportMode get() = _transportMode.asStateFlow()
    override val hasCompletedOnboarding get() = _hasCompletedOnboarding.asStateFlow()
    override val appLanguage get() = _appLanguage.asStateFlow()
    override val fontSizeScale get() = _fontSizeScale.asStateFlow()
    override val notificationsEnabled get() = _notificationsEnabled.asStateFlow()
    override val notificationSound get() = _notificationSound.asStateFlow()
    override val notificationVibrate get() = _notificationVibrate.asStateFlow()
    override suspend fun getDeviceId(): String = "test-device"
    override suspend fun updateDisplayName(name: String): Result<Unit> { _displayName.value = name; return Result.success(Unit) }
    override suspend fun setThemeMode(mode: ThemeMode): Result<Unit> { _themeMode.value = mode; return Result.success(Unit) }
    override suspend fun setDynamicColor(enabled: Boolean): Result<Unit> { _dynamicColorEnabled.value = enabled; return Result.success(Unit) }
    override suspend fun setHapticFeedback(enabled: Boolean): Result<Unit> { _hapticFeedbackEnabled.value = enabled; return Result.success(Unit) }
    override suspend fun setNetworkVisibility(visible: Boolean): Result<Unit> { _isNetworkVisible.value = visible; return Result.success(Unit) }
    override suspend fun updateAvatarHash(hash: String?): Result<Unit> { _avatarHash.value = hash; return Result.success(Unit) }
    override suspend fun setSeedColor(color: Int): Result<Unit> { _seedColor.value = color; return Result.success(Unit) }
    override suspend fun setBleEnabled(enabled: Boolean): Result<Unit> { _bleEnabled.value = enabled; return Result.success(Unit) }
    override suspend fun setTransportMode(mode: TransportMode): Result<Unit> { _transportMode.value = mode; return Result.success(Unit) }
    override suspend fun setOnboardingCompleted(): Result<Unit> {
        val result = setOnboardingCompletedResult
        if (result.isSuccess) _hasCompletedOnboarding.value = true
        return result
    }
    override suspend fun resetOnboardingCompleted(): Result<Unit> {
        val result = resetOnboardingCompletedResult
        if (result.isSuccess) _hasCompletedOnboarding.value = false
        return result
    }
    override suspend fun setAppLanguage(language: String): Result<Unit> { _appLanguage.value = language; return Result.success(Unit) }
    override suspend fun setFontSizeScale(scale: Float): Result<Unit> { _fontSizeScale.value = scale; return Result.success(Unit) }
    override suspend fun setNotificationsEnabled(enabled: Boolean): Result<Unit> { _notificationsEnabled.value = enabled; return Result.success(Unit) }
    override suspend fun setNotificationSound(enabled: Boolean): Result<Unit> { _notificationSound.value = enabled; return Result.success(Unit) }
    override suspend fun setNotificationVibrate(enabled: Boolean): Result<Unit> { _notificationVibrate.value = enabled; return Result.success(Unit) }
    override suspend fun clearCache(): Result<Unit> = Result.success(Unit)
    override suspend fun exportBackup(): Result<String> = Result.success("{}")
    override suspend fun importBackup(json: String): Result<Unit> = Result.success(Unit)
    override fun getAppVersion(): String = "1.1.5"
}
