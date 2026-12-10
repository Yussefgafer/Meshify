package com.p2p.meshify

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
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
import com.p2p.meshify.feature.onboarding.PermissionStatus
import com.p2p.meshify.feature.onboarding.PermissionRequestResult
import com.p2p.meshify.feature.onboarding.WelcomeViewModel
import com.p2p.meshify.feature.onboarding.PermissionSummaryDialog
import com.p2p.meshify.feature.onboarding.PermissionRequestCard
import com.p2p.meshify.feature.onboarding.SkipConfirmationDialog
import com.p2p.meshify.feature.onboarding.PermissionDefinitions
import com.p2p.meshify.core.domain.interfaces.WifiStateChecker
import com.p2p.meshify.core.data.local.MeshifyDatabase
import androidx.hilt.navigation.compose.hiltViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import javax.inject.Inject

private const val PERMISSION_ALREADY_GRANTED_DISPLAY_DELAY_MS = 600L
private const val PERMISSION_RESULT_AUTO_ADVANCE_DELAY_MS = 200L // Short buffer for dialog dismissal before advancing page

private fun PermissionRequestResult.toPermissionResultKey(): String = when (this) {
    PermissionRequestResult.Granted -> "granted"
    PermissionRequestResult.Denied -> "denied"
    PermissionRequestResult.DeniedPermanently -> "denied_permanently"
    PermissionRequestResult.Skipped -> "skipped"
    PermissionRequestResult.AlreadyGranted -> "already_granted"
}

private fun String.toPermissionRequestResult(): PermissionRequestResult = when (this) {
    "granted" -> PermissionRequestResult.Granted
    "denied" -> PermissionRequestResult.Denied
    "denied_permanently" -> PermissionRequestResult.DeniedPermanently
    "skipped" -> PermissionRequestResult.Skipped
    "already_granted" -> PermissionRequestResult.AlreadyGranted
    else -> PermissionRequestResult.Denied
}

/**
 * Main entry point of the Meshify application.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var database: MeshifyDatabase

    private var pendingChatPeerId by mutableStateOf<String?>(null)

    private val pendingDraftForPeer = mutableMapOf<String, String>()
    private var lastLaunchDraft: String? = null

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions.entries.all { it.value }) {
            Logger.i("MainActivity -> All permissions granted")
            startAppService()
        } else {
            Logger.w("MainActivity -> Some permissions denied")
            // App still works with LAN-only mode; BLE features will be limited
            startAppService()
        }
    }

    // Callback for onboarding permission requests
    var permissionResultCallback: ((Map<String, Boolean>) -> Unit)? = null
        internal set

    private val onboardingPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        permissionResultCallback?.invoke(results)
        permissionResultCallback = null
    }

    /**
     * Request specific permissions from the onboarding flow.
     * Returns results via the callback.
     */
    private fun requestSpecificPermissions(permissions: List<String>) {
        if (permissions.isEmpty()) return
        onboardingPermissionLauncher.launch(permissions.toTypedArray())
    }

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
                    val isDark = MaterialTheme.colorScheme.surface.toArgb().let { colorInt ->
                        val r = (colorInt shr 16 and 0xff) / 255.0
                        val g = (colorInt shr 8 and 0xff) / 255.0
                        val b = (colorInt and 0xff) / 255.0
                        (0.2126 * r + 0.7152 * g + 0.0722 * b) < 0.5
                    }

                    SideEffect {
                        enableEdgeToEdge(
                            statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { isDark },
                            navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { isDark }
                        )
                    }

                    if (!isReady) {
                        Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
                    } else {
                        Box(modifier = Modifier.fillMaxSize()) {
                            Surface(
                                modifier = Modifier.fillMaxSize(),
                                color = Color.Transparent
                            ) {
                                val effectiveStart = startDestination ?: Screen.Home

                                // Move the permission request into a UserIntent-gated point: only
                                // requested after onboarding completes and the user navigates to a
                                // feature that actually needs a permission. The eager post-onCreate
                                // prompt was removed because it popped up before any user action,
                                // making Android's "Allow only while using the app" negative state
                                // stick on the home screen.
                                LaunchedEffect(effectiveStart) {
                                    val completed = try {
                                        app.settingsRepository.hasCompletedOnboarding.first()
                                    } catch (e: Exception) {
                                        true
                                    }
                                    if (completed && effectiveStart == Screen.Home) {
                                        checkAndRequestPermissions()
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
                                                onRealDeviceTestingClick = {
                                                    if (BuildConfig.DEBUG) navController.navigate(Screen.RealDeviceTesting)
                                                },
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
                                    onRealDeviceTestingRoute = {
                                        if (BuildConfig.DEBUG) {
                                            val vm: com.p2p.meshify.feature.realdevicetesting.ui.RealDeviceTestingViewModel =
                                                androidx.lifecycle.viewmodel.compose.viewModel(
                                                    factory = com.p2p.meshify.feature.realdevicetesting.ui.RealDeviceTestingViewModel.factory(
                                                        context = context,
                                                        chatRepository = app.chatRepository,
                                                        database = database
                                                    )
                                                )
                                            com.p2p.meshify.feature.realdevicetesting.ui.RealDeviceTestScreen(
                                                viewModel = vm,
                                                onNavigateBack = { navController.popBackStack() }
                                            )
                                        }
                                    },
                                    onOnboardingRoute = {
                                        OnboardingRoute(
                                            activity = this@MainActivity,
                                            settingsRepository = app.settingsRepository,
                                            onNavigateToHome = {
                                                navController.navigate(Screen.Home) {
                                                    popUpTo(Screen.Onboarding) { inclusive = true }
                                                }
                                            },
                                            onRequestPermissions = { perms ->
                                                requestSpecificPermissions(perms)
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

    private fun checkAndRequestPermissions() {
        val permissions = mutableListOf(
            Manifest.permission.ACCESS_WIFI_STATE,
            Manifest.permission.CHANGE_WIFI_STATE,
            Manifest.permission.CHANGE_WIFI_MULTICAST_STATE,
            Manifest.permission.ACCESS_NETWORK_STATE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            permissions.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        // Android 12+ (API 31): Request BLE runtime permissions
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
            permissions.add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissionLauncher.launch(missing.toTypedArray())
        } else {
            startAppService()
        }
    }
}

/**
 * Onboarding flow composable.
 * 3 pages: Welcome → How It Works → Permissions.
 * Handles language switching, permission requests, and navigation.
 */
@Composable
private fun OnboardingRoute(
    activity: MainActivity,
    settingsRepository: com.p2p.meshify.domain.repository.ISettingsRepository,
    onNavigateToHome: () -> Unit,
    onRequestPermissions: (List<String>) -> Unit,
    onStartService: () -> Unit
) {
    val onboardingViewModel: WelcomeViewModel = hiltViewModel()
    val permissions = PermissionDefinitions.getPermissions()
    val scope = rememberCoroutineScope()

    // Hoist LocalContext to top level
    val context = LocalContext.current

    // Language: "en" or "ar"
    val currentLang by settingsRepository.appLanguage.collectAsState(initial = "en")

    // Permission flow state
    var isPermissionFlowActive by rememberSaveable { mutableStateOf(false) }
    var currentPermissionIndex by rememberSaveable { mutableStateOf(0) }
    val permissionResults = rememberSaveable(
        saver = listSaver<SnapshotStateMap<String, PermissionRequestResult>, String>(
            save = { map -> map.flatMap { (k, v) -> listOf(k, v.toPermissionResultKey()) } },
            restore = { list ->
                mutableStateMapOf<String, PermissionRequestResult>().apply {
                    for (i in list.indices step 2) {
                        this[list[i]] = list[i + 1].toPermissionRequestResult()
                    }
                }
            }
        )
    ) { mutableStateMapOf() }
    var advanceTrigger by remember { mutableIntStateOf(0) }
    var showSummaryDialog by rememberSaveable { mutableStateOf(false) }
    var showSkipConfirm by rememberSaveable { mutableStateOf(false) }

    // Wire permission result callback from Activity — single persistent callback
    DisposableEffect(activity) {
        val callback: (Map<String, Boolean>) -> Unit = { results ->
            val currentPerm = permissions.getOrNull(currentPermissionIndex)
            if (currentPerm != null) {
                val isGranted = results.values.all { it }
                permissionResults[currentPerm.id] = if (isGranted) {
                    PermissionRequestResult.Granted
                } else {
                    val wasDeniedPermanently = currentPerm.androidPermissions.any { p ->
                        results[p] == false && !activity.shouldShowRequestPermissionRationale(p)
                    }
                    if (wasDeniedPermanently) {
                        PermissionRequestResult.DeniedPermanently
                    } else {
                        PermissionRequestResult.Denied
                    }
                }
                advanceTrigger++
            }
        }
        activity.permissionResultCallback = callback
        onDispose {
            activity.permissionResultCallback = null
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        WelcomeScreen(
            viewModel = onboardingViewModel,
            currentLang = currentLang,
            onLangChange = { newLang ->
                scope.launch {
                    settingsRepository.setAppLanguage(newLang)
                    activity.recreate()
                }
            },
            permissionStatuses = permissions.associate {
                val res = permissionResults[it.id]
                it.id to when (res) {
                    PermissionRequestResult.Granted -> PermissionStatus.Granted
                    PermissionRequestResult.Denied -> PermissionStatus.Denied
                    PermissionRequestResult.DeniedPermanently -> PermissionStatus.DeniedPermanently
                    PermissionRequestResult.AlreadyGranted -> PermissionStatus.AlreadyGranted
                    PermissionRequestResult.Skipped -> PermissionStatus.Skipped
                    else -> PermissionStatus.NotAsked
                }
            },
            onNextClick = {
                // Page 3 "Get Started" → start permission flow
                isPermissionFlowActive = true
                currentPermissionIndex = 0
            },
            onSkipClick = {
                showSkipConfirm = true
            }
        )

        // Permission flow: show cards one by one
        if (isPermissionFlowActive && currentPermissionIndex < permissions.size) {
            val perm = permissions[currentPermissionIndex]

            // Check if already granted
            val alreadyGranted = perm.androidPermissions.all { pid ->
                android.content.pm.PackageManager.PERMISSION_GRANTED ==
                    context.checkSelfPermission(pid)
            }

            if (alreadyGranted) {
                LaunchedEffect(perm.id) {
                    permissionResults[perm.id] = PermissionRequestResult.AlreadyGranted
                    kotlinx.coroutines.delay(PERMISSION_ALREADY_GRANTED_DISPLAY_DELAY_MS)
                    currentPermissionIndex++
                    // If we reached the end of the flow, show the summary dialog
                    if (currentPermissionIndex >= permissions.size) {
                        isPermissionFlowActive = false
                        showSummaryDialog = true
                    }
                }
            } else {
                PermissionRequestCard(
                    permission = perm,
                    onAllowClick = {
                        onRequestPermissions(perm.androidPermissions)
                    },
                    onDenyClick = {
                        permissionResults[perm.id] = PermissionRequestResult.Denied
                        advanceTrigger++
                    },
                    onRequestDismiss = {
                        isPermissionFlowActive = false
                        showSummaryDialog = true
                    }
                )
            }
        }

        // Auto-advance after permission result
        LaunchedEffect(advanceTrigger) {
            if (advanceTrigger > 0) {
                kotlinx.coroutines.delay(PERMISSION_RESULT_AUTO_ADVANCE_DELAY_MS)
                if (currentPermissionIndex < permissions.size) {
                    currentPermissionIndex++
                }
                // If we reached the end, show summary
                if (currentPermissionIndex >= permissions.size) {
                    isPermissionFlowActive = false
                    showSummaryDialog = true
                }
            }
        }
    }

    // Show summary when all permissions processed
    if (showSummaryDialog) {
        val grantedCount = permissionResults.count {
            it.value == PermissionRequestResult.Granted || it.value == PermissionRequestResult.AlreadyGranted
        }
        PermissionSummaryDialog(
            grantedCount = grantedCount,
            totalCount = permissions.size,
            permissionResults = permissionResults.toMap(),
            onStartClick = {
                activity.lifecycleScope.launch {
                    settingsRepository.setOnboardingCompleted()
                    onStartService()
                }
                onNavigateToHome()
            },
            onDismiss = {
                showSummaryDialog = false
            }
        )
    }

    // Skip confirmation
    if (showSkipConfirm) {
        SkipConfirmationDialog(
            onStayClick = { showSkipConfirm = false },
            onLeaveClick = {
                showSkipConfirm = false
                isPermissionFlowActive = false
                // Mark all remaining unprocessed permissions as Skipped
                for (i in currentPermissionIndex until permissions.size) {
                    val perm = permissions[i]
                    if (perm.id !in permissionResults) {
                        permissionResults[perm.id] = PermissionRequestResult.Skipped
                    }
                }
                activity.lifecycleScope.launch {
                    settingsRepository.setOnboardingCompleted()
                    onStartService()
                }
                onNavigateToHome()
            }
        )
    }
}
