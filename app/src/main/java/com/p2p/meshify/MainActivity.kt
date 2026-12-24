package com.p2p.meshify

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.lifecycleScope
import androidx.navigation.compose.rememberNavController
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.core.util.NotificationHelper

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
import androidx.hilt.navigation.compose.hiltViewModel
import dagger.hilt.android.AndroidEntryPoint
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

    private var pendingChatPeerId by mutableStateOf<String?>(null)

    private val pendingDraftForPeer = mutableMapOf<String, String>()
    private var lastLaunchDraft: String? = null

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

        pendingChatPeerId = intent?.getStringExtra(NotificationHelper.EXTRA_CHAT_PEER_ID)
        // captured into pendingDraftForPeer when navigation actually happens
        lastLaunchDraft = intent?.getStringExtra(NotificationHelper.EXTRA_REPLY_TEXT)

        setContent {
            val settingsRepo = app.settingsRepository
            val themeMode by settingsRepo.themeMode.collectAsState(initial = com.p2p.meshify.domain.repository.ThemeMode.SYSTEM)
            val dynamicColor by settingsRepo.dynamicColorEnabled.collectAsState(initial = true)
            val seedColor by settingsRepo.seedColor.collectAsState(initial = 0xFF006D68.toInt())
            val fontSizeScale by settingsRepo.fontSizeScale.collectAsState(initial = 1f)

            var isReady by remember { mutableStateOf(false) }
            var startDestination by remember { mutableStateOf<Screen?>(null) }
            val navController = rememberNavController()

            LaunchedEffect(Unit) {
                try {
                    withContext(Dispatchers.IO) {
                        app.chatRepository
                        app.transportManager

                        // Check if onboarding was completed
                        val completed = app.settingsRepository.hasCompletedOnboarding.first()
                        startDestination = if (completed) Screen.Home else Screen.Onboarding
                    }
                    isReady = true
                } catch (e: Exception) {
                    startDestination = Screen.Home // fallback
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

                                LaunchedEffect(effectiveStart) {
                                    if (effectiveStart == Screen.Home) {
                                        // MutableState.collect doesn't exist in compose-runtime 1.11.3;
                                        // snapshotFlow is the equivalent bridge (emits current value, then changes).
                                        snapshotFlow { pendingChatPeerId }.collect { peerId ->
                                            if (!peerId.isNullOrBlank()) {
                                                val chatName = withContext(Dispatchers.IO) {
                                                    database.chatDao().getChatById(peerId)?.peerName
                                                }
                                                if (!lastLaunchDraft.isNullOrBlank()) {
                                                    pendingDraftForPeer[peerId] = lastLaunchDraft!!
                                                    lastLaunchDraft = null
                                                }
                                                navController.navigate(Screen.Chat(peerId, chatName))
                                                pendingChatPeerId = null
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
                                            onChatClick = { chat -> navController.navigate(Screen.Chat(chat.peerId, chat.peerName)) },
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
                                            onPeerClick = { peer -> navController.navigate(Screen.Chat(peer.id, peer.name)) },
                                            onBackClick = { navController.popBackStack() }
                                        )
                                    },
                                    onChatRoute = { peerId, peerName ->
                                        // Use Hilt to create the ViewModel with SavedStateHandle.
                                        // peerId and peerName are read from SavedStateHandle by the ViewModel.
                                        val savedStateHandle = androidx.lifecycle.SavedStateHandle()
                                        savedStateHandle.set("peerId", peerId)
                                        savedStateHandle.set("peerName", peerName ?: "Peer")
                                        pendingDraftForPeer.remove(peerId)?.let { draft ->
                                            savedStateHandle.set("draftText", draft)
                                        }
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
                                                    lifecycleScope.launch {
                                                        app.settingsRepository.resetOnboardingCompleted()
                                                    }
                                                    navController.navigate(Screen.Onboarding) {
                                                        popUpTo(Screen.Home) { inclusive = true }
                                                    }
                                                }
                                            )
                                        }
                                    },
                                    onOnboardingRoute = {
                                        OnboardingRoute(
                                            settingsRepository = app.settingsRepository,
                                            onNavigateToHome = {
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(NotificationHelper.EXTRA_CHAT_PEER_ID)?.let {
            pendingChatPeerId = it
        }
        lastLaunchDraft = intent.getStringExtra(NotificationHelper.EXTRA_REPLY_TEXT)
    }

    private fun startAppService() {
        MeshForegroundService.start(this)
    }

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

    fun finish() {
        if (finished) return
        finished = true
        scope.launch {
            // Navigate only after the completion write and service start finish;
            // navigating first pops this route and cancels its composition scope.
            settingsRepository.setOnboardingCompleted()
            onStartService()
            onNavigateToHome()
        }
    }

    WelcomeScreen(
        viewModel = onboardingViewModel,
        onFinish = { finish() }
    )
}
