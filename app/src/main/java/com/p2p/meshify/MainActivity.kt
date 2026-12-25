package com.p2p.meshify

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.LocaleList
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.SavedStateViewModelFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.domain.repository.ISettingsRepository

import com.p2p.meshify.service.MeshForegroundService
import com.p2p.meshify.core.ui.navigation.MeshifyNavHost
import com.p2p.meshify.core.ui.navigation.Screen
import com.p2p.meshify.core.ui.theme.MeshifyTheme
import com.p2p.meshify.core.ui.hooks.rememberPremiumHaptics
import com.p2p.meshify.core.ui.hooks.LocalPremiumHaptics
import com.p2p.meshify.feature.home.RecentChatsScreen
import com.p2p.meshify.feature.home.RecentChatsViewModel
import com.p2p.meshify.feature.discovery.DiscoveryScreen
import com.p2p.meshify.feature.discovery.DiscoveryViewModel
import com.p2p.meshify.feature.chat.ChatScreen
import com.p2p.meshify.feature.chat.ChatViewModel
import com.p2p.meshify.feature.settings.SettingsScreen
import com.p2p.meshify.feature.settings.SettingsViewModel
import com.p2p.meshify.feature.settings.DeveloperScreen
import com.p2p.meshify.feature.settings.DeveloperViewModel
import com.p2p.meshify.BuildConfig
import com.p2p.meshify.feature.onboarding.WelcomeScreen
import com.p2p.meshify.feature.onboarding.WelcomeViewModel
import com.p2p.meshify.core.data.local.MeshifyDatabase
import androidx.annotation.VisibleForTesting
import androidx.hilt.navigation.compose.hiltViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Main entry point of the Meshify application.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var database: MeshifyDatabase

    @VisibleForTesting
    internal var pendingChatLaunch by mutableStateOf<ChatLaunchRequest?>(null)

    @VisibleForTesting
    internal val pendingChatDrafts = PendingChatDrafts()

    override fun attachBaseContext(newBase: Context) {
        // Must resolve synchronously here: getApplication() is still null during attach,
        // so the app instance is reached via MeshifyApp.instance instead.
        val lang = try {
            runBlocking { MeshifyApp.instance.settingsRepository.appLanguage.first() }
        } catch (e: Exception) {
            Logger.e("MainActivity -> Failed to load language", e)
            null
        }
        if (lang == null) {
            super.attachBaseContext(newBase)
            return
        }
        val locale = java.util.Locale.forLanguageTag(lang)
        java.util.Locale.setDefault(locale)
        val config = Configuration(newBase.resources.configuration)
        config.setLocales(LocaleList(locale))
        super.attachBaseContext(newBase.createConfigurationContext(config))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val app = application as MeshifyApp

        initializeChatLaunchState(savedInstanceState, intent)

        setContent {
            val settingsRepo = app.settingsRepository
            val themeMode by settingsRepo.themeMode.collectAsState(initial = com.p2p.meshify.domain.repository.ThemeMode.SYSTEM)
            val dynamicColor by settingsRepo.dynamicColorEnabled.collectAsState(initial = true)
            val seedColor by settingsRepo.seedColor.collectAsState(initial = 0xFF006D68.toInt())
            val fontSizeScale by settingsRepo.fontSizeScale.collectAsState(initial = 1f)

            var isReady by remember { mutableStateOf(false) }
            var startDestination by remember { mutableStateOf<Screen?>(null) }
            var chatLaunchEnabled by remember { mutableStateOf(false) }
            val navController = rememberNavController()

            LaunchedEffect(Unit) {
                try {
                    withContext(Dispatchers.IO) {
                        app.chatRepository
                        app.transportManager

                        // Check if onboarding was completed
                        val completed = app.settingsRepository.hasCompletedOnboarding.first()
                        val destination = startDestinationFor(completed)
                        startDestination = destination
                        chatLaunchEnabled = destination == Screen.Home
                    }
                    isReady = true
                } catch (e: Exception) {
                    startDestination = Screen.Home // fallback
                    chatLaunchEnabled = true
                    isReady = true
                }
            }

            val premiumHaptics = rememberPremiumHaptics(settingsRepo)

            MeshifyTheme(
                themeMode = themeMode.name,
                dynamicColor = dynamicColor,
                seedColor = Color(seedColor),
                fontSizeScale = fontSizeScale
            ) {
                CompositionLocalProvider(LocalPremiumHaptics provides premiumHaptics) {
                    val context = LocalContext.current

                    if (!isReady) {
                        Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
                    } else {
                        Box(modifier = Modifier.fillMaxSize()) {
                            Surface(
                                modifier = Modifier.fillMaxSize(),
                                color = Color.Transparent
                            ) {
                                val effectiveStart = startDestination ?: Screen.Home

                                LaunchedEffect(effectiveStart) {
                                    if (effectiveStart == Screen.Home) {
                                        // Returning users reach Home without going through
                                        // onboarding, so the foreground service must start here.
                                        startAppService()
                                    }
                                }

                                LaunchedEffect(chatLaunchEnabled) {
                                    if (chatLaunchEnabled) {
                                        collectChatLaunches(navController) { peerId ->
                                            withContext(Dispatchers.IO) {
                                                database.chatDao().getChatById(peerId)?.peerName
                                            }
                                        }
                                    }
                                }

                                MeshifyNavHost(
                                    navController = navController,
                                    startDestination = effectiveStart,
                                    onHomeRoute = {
                                        val homeViewModel: RecentChatsViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                                            factory = object : androidx.lifecycle.ViewModelProvider.Factory {
                                                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                                                    @Suppress("UNCHECKED_CAST")
                                                    return RecentChatsViewModel(app.chatRepository) as T
                                                }
                                            }
                                        )
                                        RecentChatsScreen(
                                            viewModel = homeViewModel,
                                            onChatClick = { chat ->
                                                navController.navigate(Screen.Chat(chat.peerId, chat.peerName)) {
                                                    launchSingleTop = true
                                                }
                                            },
                                            onDiscoverClick = { navController.navigate(Screen.Discovery) },
                                            onSettingsClick = { navController.navigate(Screen.Settings) }
                                        )
                                    },
                                    onDiscoveryRoute = {
                                        val discoveryViewModel: DiscoveryViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                                            factory = object : androidx.lifecycle.ViewModelProvider.Factory {
                                                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                                                    @Suppress("UNCHECKED_CAST")
                                                    return DiscoveryViewModel(
                                                        app.transportManager,
                                                        app.wifiStateChecker,
                                                        app.settingsRepository
                                                    ) as T
                                                }
                                            }
                                        )
                                        DiscoveryScreen(
                                            viewModel = discoveryViewModel,
                                            onPeerClick = { peer ->
                                                navController.navigate(Screen.Chat(peer.id, peer.name)) {
                                                    launchSingleTop = true
                                                }
                                            },
                                            onBackClick = { navController.popBackStack() }
                                        )
                                    },
                                    onChatRoute = { peerId, peerName ->
                                        // Use Hilt to create the ViewModel with SavedStateHandle.
                                        // peerId and peerName are read from SavedStateHandle by the ViewModel.
                                        val initialState = Bundle().apply {
                                            putString("peerId", peerId)
                                            putString("peerName", peerName ?: "Peer")
                                            pendingChatDrafts.take(peerId)?.let { putString("draftText", it) }
                                        }
                                        val savedStateHandle = ViewModelProvider(
                                            this@MainActivity,
                                            SavedStateViewModelFactory(application, this@MainActivity, initialState)
                                        )[peerId, ChatLaunchArgsViewModel::class.java].savedStateHandle
                                        val chatViewModel: ChatViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                                            key = peerId,
                                            factory = object : androidx.lifecycle.ViewModelProvider.Factory {
                                                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                                                    @Suppress("UNCHECKED_CAST")
                                                    return ChatViewModel(
                                                        context = context,
                                                        savedStateHandle = savedStateHandle,
                                                        repository = app.chatRepository
                                                    ) as T
                                                }
                                            }
                                        )
                                        ChatScreen(
                                            viewModel = chatViewModel,
                                            peerId = peerId,
                                            peerName = peerName ?: "Peer",
                                            foregroundChatState = app.foregroundChatState,
                                            onBackClick = { navController.popBackStack() }
                                        )
                                    },
                                    onSettingsRoute = {
                                        val settingsViewModel: SettingsViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                                            factory = object : androidx.lifecycle.ViewModelProvider.Factory {
                                                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                                                    @Suppress("UNCHECKED_CAST")
                                                    return SettingsViewModel(app.settingsRepository, app.transportManager) as T
                                                }
                                            }
                                        )
                                        SettingsScreen(
                                            viewModel = settingsViewModel,
                                            onBackClick = { navController.popBackStack() },
                                            onDeveloperModeClick = {
                                                if (BuildConfig.DEBUG) navController.navigate(Screen.Developer)
                                            }
                                        )
                                    },
                                    onDeveloperRoute = {
                                        if (BuildConfig.DEBUG) {
                                            val developerViewModel: DeveloperViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                                                factory = object : androidx.lifecycle.ViewModelProvider.Factory {
                                                    override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                                                        @Suppress("UNCHECKED_CAST")
                                                        return DeveloperViewModel(
                                                            chatDao = database.chatDao(),
                                                            messageDao = database.messageDao(),
                                                            pendingMessageDao = database.pendingMessageDao()
                                                        ) as T
                                                    }
                                                }
                                            )
                                            DeveloperScreen(
                                                viewModel = developerViewModel,
                                                onBackClick = { navController.popBackStack() },
                                                onResetOnboardingClick = {
                                                    val saved = persistOnboardingReset(app.settingsRepository)
                                                    if (saved) {
                                                        navController.navigate(Screen.Onboarding) {
                                                            popUpTo(Screen.Home) { inclusive = true }
                                                        }
                                                    }
                                                    saved
                                                }
                                            )
                                        }
                                    },
                                    onOnboardingRoute = {
                                        OnboardingRoute(
                                            settingsRepository = app.settingsRepository,
                                            onNavigateToHome = {
                                                chatLaunchEnabled = true
                                                navController.navigate(Screen.Home) {
                                                    popUpTo(Screen.Onboarding) { inclusive = true }
                                                }
                                            },
                                            onStartService = {
                                                startAppService()
                                            }
                                        )
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        saveChatLaunchStateInto(outState)
    }

    @VisibleForTesting
    internal fun saveChatLaunchStateInto(outState: Bundle) {
        saveChatLaunchState(outState, pendingChatLaunch, pendingChatDrafts)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Publish the new intent first so getIntent() reflects it after
        // recreation; consume() then strips the chat extras from it.
        setIntent(intent)
        val launchRequest = ChatLaunchIntents.consume(intent)
        if (launchRequest != null) {
            pendingChatLaunch = launchRequest
        }
    }

    @VisibleForTesting
    internal fun initializeChatLaunchState(savedInstanceState: Bundle?, intent: Intent?) {
        val launchRequest = ChatLaunchIntents.consume(intent)
        pendingChatLaunch = resolveInitialChatLaunch(savedInstanceState, launchRequest)
        if (savedInstanceState != null) {
            restorePendingChatDrafts(savedInstanceState, pendingChatDrafts)
        }
        // consume() already stripped the extras from this intent; publish it
        // back as the activity intent so recreation cannot replay them.
        intent?.let { setIntent(it) }
    }

    @VisibleForTesting
    internal suspend fun collectChatLaunches(
        navController: NavHostController,
        loadChatName: suspend (String) -> String?,
    ) {
        // MutableState.collect doesn't exist in compose-runtime 1.11.3;
        // snapshotFlow is the equivalent bridge (emits current value, then changes).
        snapshotFlow { pendingChatLaunch }.collect { request ->
            if (request != null) {
                handlePendingChatLaunch(request, navController, loadChatName)
            }
        }
    }

    internal suspend fun handlePendingChatLaunch(
        request: ChatLaunchRequest,
        navController: NavHostController,
        loadChatName: suspend (String) -> String?,
    ) {
        try {
            val action = chatLaunchAction(request, navController.visibleEntries.value)
            stageLaunchDraft(action, pendingChatDrafts)
            when (action) {
                is ChatLaunchAction.OpenAlreadyVisible -> {
                    // The chat is already open: keep the visible
                    // screen and its composing text, drop the draft.
                }
                is ChatLaunchAction.ReturnToExistingChat -> {
                    // Pop by entry id until the exact targeted Chat entry is on
                    // top; a destination-id pop would stop at a different Chat.
                    while (navController.currentBackStackEntry != null &&
                        navController.currentBackStackEntry?.id != action.entryId
                    ) {
                        if (!navController.popBackStack()) break
                    }
                    if (navController.currentBackStackEntry?.id != action.entryId) {
                        navigateToChat(navController, action.peerId, loadChatName)
                    }
                }
                is ChatLaunchAction.OpenChat -> {
                    navigateToChat(navController, action.peerId, loadChatName)
                }
            }
            // A newer request may have arrived while this one navigated;
            // clearing only this request keeps the newer one queued for the
            // next snapshotFlow emission.
            if (pendingChatLaunch == request) pendingChatLaunch = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e("MainActivity -> Failed to open chat from notification for ${request.peerId}", e)
            // snapshotFlow does not re-emit an unchanged request, so leaving
            // it set would strand the launch until recreation. The draft was
            // already staged and stays queued for when the chat is opened.
            if (pendingChatLaunch == request) pendingChatLaunch = null
        }
    }

    private suspend fun navigateToChat(
        navController: NavHostController,
        peerId: String,
        loadChatName: suspend (String) -> String?,
    ) {
        val chatName = try {
            loadChatName(peerId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A missing name is cosmetic: still open the chat
            // rather than dropping the navigation and draft.
            Logger.w(
                "MainActivity -> Could not load chat name for $peerId; opening chat without it: ${e.message}"
            )
            null
        }
        navController.navigate(Screen.Chat(peerId, chatName)) {
            launchSingleTop = true
        }
    }

    private fun startAppService() {
        MeshForegroundService.start(this)
    }

}

/**
 * A chat destination requested by a notification intent: the peer to open
 * and, for a failed-reply retry tap, the draft text to prefill.
 */
internal data class ChatLaunchRequest(
    val peerId: String,
    val draftText: String?,
)

/**
 * One-shot reader for chat launch extras on [MainActivity] intents.
 *
 * [consume] removes both extras from the intent it reads, so the same
 * intent object delivered again on recreation yields no request instead of
 * replaying the navigation and draft. Callers publish the consumed intent
 * with `setIntent` so `getIntent()` stays clean for the next recreation.
 */
internal object ChatLaunchIntents {

    fun consume(intent: Intent?): ChatLaunchRequest? {
        if (intent == null) return null
        val peerId = intent.getStringExtra(NotificationHelper.EXTRA_CHAT_PEER_ID)
        val draftText = intent.getStringExtra(NotificationHelper.EXTRA_REPLY_TEXT)
        intent.removeExtra(NotificationHelper.EXTRA_CHAT_PEER_ID)
        intent.removeExtra(NotificationHelper.EXTRA_REPLY_TEXT)
        if (peerId.isNullOrBlank()) return null
        return ChatLaunchRequest(
            peerId = peerId,
            draftText = draftText?.takeIf { it.isNotBlank() },
        )
    }
}

/**
 * Drafts waiting to prefill a chat when its destination is entered.
 * [take] removes the draft, so each draft is applied at most once.
 */
internal class PendingChatDrafts {

    private val drafts = mutableMapOf<String, String>()

    fun put(peerId: String, draftText: String?) {
        if (!draftText.isNullOrBlank()) {
            drafts[peerId] = draftText
        }
    }

    fun take(peerId: String): String? = drafts.remove(peerId)

    /** Snapshot for [saveChatLaunchState] so a rotation keeps undelivered drafts. */
    fun snapshot(): Map<String, String> = drafts.toMap()

    fun restore(snapshot: Map<String, String>) {
        drafts.clear()
        drafts.putAll(snapshot)
    }
}

/**
 * Navigation decision for a pending chat launch. A chat that is already on
 * top is only given its draft once more in memory; otherwise the chat route
 * is pushed (with [launchSingleTop]) and receives the draft. Keeping this
 * decision pure lets recreation and already-open cases be tested directly.
 */
internal sealed interface ChatLaunchAction {
    data class OpenChat(val peerId: String, val draftText: String?) : ChatLaunchAction
    data class OpenAlreadyVisible(val peerId: String) : ChatLaunchAction
    data class ReturnToExistingChat(val entryId: String, val peerId: String) : ChatLaunchAction
}

/**
 * Chooses the launch action from the whole back stack, so a notification for
 * a chat below another destination returns to that entry instead of pushing
 * a duplicate Chat route.
 */
internal fun chatLaunchAction(
    request: ChatLaunchRequest,
    backStack: List<NavBackStackEntry>,
): ChatLaunchAction {
    val existing = backStack.lastOrNull { entry ->
        runCatching { entry.toRoute<Screen.Chat>().peerId == request.peerId }.getOrDefault(false)
    }
    return when (existing) {
        null -> ChatLaunchAction.OpenChat(request.peerId, request.draftText)
        backStack.lastOrNull() -> ChatLaunchAction.OpenAlreadyVisible(request.peerId)
        else -> ChatLaunchAction.ReturnToExistingChat(existing.id, request.peerId)
    }
}

/**
 * Deliver or drop the launch draft for [action]. A chat that is already on
 * the stack keeps its composing text, so any queued draft is discarded;
 * every other chat receives the notification draft when its route composes.
 */
internal fun stageLaunchDraft(action: ChatLaunchAction, drafts: PendingChatDrafts) {
    when (action) {
        is ChatLaunchAction.OpenAlreadyVisible -> drafts.take(action.peerId)
        is ChatLaunchAction.ReturnToExistingChat -> drafts.take(action.peerId)
        is ChatLaunchAction.OpenChat -> drafts.put(action.peerId, action.draftText)
    }
}

/** Start destination for a returning user (Home) or a new user (Onboarding). */
internal fun startDestinationFor(hasCompletedOnboarding: Boolean): Screen =
    if (hasCompletedOnboarding) Screen.Home else Screen.Onboarding

/**
 * Persists onboarding completion, logging any failure. Returns true only when
 * the write landed, so callers show feedback and keep the finish action
 * retryable instead of navigating as if onboarding had been saved.
 */
internal suspend fun persistOnboardingCompletion(settingsRepository: ISettingsRepository): Boolean {
    val result = try {
        settingsRepository.setOnboardingCompleted()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Logger.e("MainActivity -> Failed to save onboarding completion", e)
        return false
    }
    if (result.isFailure) {
        Logger.e("MainActivity -> Failed to save onboarding completion", result.exceptionOrNull())
    }
    return result.isSuccess
}

/**
 * Clears the onboarding-completed flag, logging any failure. Returns true
 * only when the write landed, so a failed reset shows feedback and stays on
 * the current screen instead of navigating as if the reset had happened.
 */
internal suspend fun persistOnboardingReset(settingsRepository: ISettingsRepository): Boolean {
    val result = try {
        settingsRepository.resetOnboardingCompleted()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Logger.e("MainActivity -> Failed to reset onboarding", e)
        return false
    }
    if (result.isFailure) {
        Logger.e("MainActivity -> Failed to reset onboarding", result.exceptionOrNull())
    }
    return result.isSuccess
}

private const val KEY_PENDING_CHAT_PEER = "meshify.pending_chat_peer"
private const val KEY_PENDING_CHAT_DRAFT = "meshify.pending_chat_draft"
private const val KEY_PENDING_CHAT_DRAFTS = "meshify.pending_chat_drafts"

/**
 * Chooses the launch request a (re)created activity should use. A saved
 * instance state owns the pending request because the original intent may
 * still carry extras from the system; a fresh create consumes the intent.
 */
internal fun resolveInitialChatLaunch(
    savedInstanceState: Bundle?,
    launchRequest: ChatLaunchRequest?,
): ChatLaunchRequest? =
    if (savedInstanceState != null) {
        restorePendingChatLaunch(savedInstanceState)
    } else {
        launchRequest
    }

internal fun restorePendingChatLaunch(savedInstanceState: Bundle?): ChatLaunchRequest? {
    val peerId = savedInstanceState?.getString(KEY_PENDING_CHAT_PEER)?.takeIf { it.isNotBlank() } ?: return null
    val draft = savedInstanceState.getString(KEY_PENDING_CHAT_DRAFT)?.takeIf { it.isNotBlank() }
    return ChatLaunchRequest(peerId, draft)
}

internal fun saveChatLaunchState(
    outState: Bundle,
    pending: ChatLaunchRequest?,
    drafts: PendingChatDrafts,
) {
    outState.putString(KEY_PENDING_CHAT_PEER, pending?.peerId)
    outState.putString(KEY_PENDING_CHAT_DRAFT, pending?.draftText)
    val draftsBundle = Bundle()
    drafts.snapshot().forEach { (peerId, draft) -> draftsBundle.putString(peerId, draft) }
    outState.putBundle(KEY_PENDING_CHAT_DRAFTS, draftsBundle)
}

internal fun restorePendingChatDrafts(savedInstanceState: Bundle?, drafts: PendingChatDrafts) {
    val restored = mutableMapOf<String, String>()
    savedInstanceState?.getBundle(KEY_PENDING_CHAT_DRAFTS)?.let { bundle ->
        bundle.keySet().forEach { peerId ->
            bundle.getString(peerId)?.let { draft -> restored[peerId] = draft }
        }
    }
    drafts.restore(restored)
}

/**
 * Onboarding route: two pages (Intro, then Permissions). Finishing or
 * confirming Skip saves completion, starts the foreground service, and
 * navigates Home exactly once. No permission is requested automatically
 * after onboarding.
 */
@Composable
private fun OnboardingRoute(
    settingsRepository: com.p2p.meshify.domain.repository.ISettingsRepository,
    onNavigateToHome: () -> Unit,
    onStartService: () -> Unit
) {
    val onboardingViewModel: WelcomeViewModel = hiltViewModel()
    val scope = rememberCoroutineScope()
    var finished by remember { mutableStateOf(false) }
    // A saved counter (not a boolean flag) so every failure re-triggers the
    // effect below and a failure pending across rotation is not dropped.
    var saveFailureCount by rememberSaveable { mutableIntStateOf(0) }
    val snackbarHostState = remember { SnackbarHostState() }
    val saveFailedMessage = stringResource(
        com.p2p.meshify.feature.settings.R.string.settings_error_save_failed
    )

    LaunchedEffect(saveFailureCount) {
        val shownCount = saveFailureCount
        if (shownCount > 0) {
            snackbarHostState.showSnackbar(saveFailedMessage)
            if (saveFailureCount == shownCount) saveFailureCount = 0
        }
    }

    fun finish() {
        if (finished) return
        finished = true
        scope.launch {
            // Navigate only after the completion write succeeds and the service
            // starts; navigating first pops this route and cancels its scope.
            if (persistOnboardingCompletion(settingsRepository)) {
                onStartService()
                onNavigateToHome()
            } else {
                // Keep the finish action retryable and tell the user the save
                // failed instead of silently doing nothing on Next/Skip.
                finished = false
                saveFailureCount++
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        WelcomeScreen(
            viewModel = onboardingViewModel,
            onFinish = { finish() },
            modifier = Modifier.padding(innerPadding)
        )
    }
}

private class ChatLaunchArgsViewModel(val savedStateHandle: SavedStateHandle) : ViewModel()
