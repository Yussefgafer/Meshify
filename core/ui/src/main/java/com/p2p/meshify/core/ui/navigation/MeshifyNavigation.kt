package com.p2p.meshify.core.ui.navigation

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntOffset
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.toRoute

/**
 * Core navigation host for Meshify.
 * Provides the base navigation structure with composable routes.
 * 
 * Note: This is a generic navigation container. 
 * Actual screen composables and ViewModels should be provided from the app module.
 */
@Composable
fun MeshifyNavHost(
    navController: NavHostController,
    startDestination: Screen = Screen.Home,
    onOnboardingRoute: @Composable () -> Unit = { MissingComposable() },
    onHomeRoute: @Composable () -> Unit = { MissingComposable() },
    onDiscoveryRoute: @Composable () -> Unit = { MissingComposable() },
    onChatRoute: @Composable (peerId: String, peerName: String?) -> Unit = { _, _ -> MissingComposable() },
    onSettingsRoute: @Composable () -> Unit = { MissingComposable() },
    onDeveloperRoute: @Composable () -> Unit = { MissingComposable() },
    onRealDeviceTestingRoute: @Composable () -> Unit = { MissingComposable() }
) {
    // MD3E motion: every route move comes from the theme's motion scheme.
    // Entering slides a short distance and fades in; exiting leaves faster.
    // Slide signs follow layout direction so Arabic navigation moves forward too.
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    val enterTransition = fadeIn(
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    ) + slideInHorizontally(
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>(),
        initialOffsetX = { direction * it / 12 }
    )
    val exitTransition = fadeOut(
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    ) + slideOutHorizontally(
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec<IntOffset>(),
        targetOffsetX = { -direction * it / 16 }
    )
    val popEnterTransition = fadeIn(
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    ) + slideInHorizontally(
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>(),
        initialOffsetX = { -direction * it / 16 }
    )
    val popExitTransition = fadeOut(
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    ) + slideOutHorizontally(
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec<IntOffset>(),
        targetOffsetX = { direction * it / 12 }
    )

    NavHost(
        navController = navController,
        startDestination = startDestination,
        enterTransition = { enterTransition },
        exitTransition = { exitTransition },
        popEnterTransition = { popEnterTransition },
        popExitTransition = { popExitTransition }
    ) {
        composable<Screen.Onboarding> {
            onOnboardingRoute()
        }

        composable<Screen.Home> {
            onHomeRoute()
        }

        composable<Screen.Discovery> {
            onDiscoveryRoute()
        }

        composable<Screen.Chat> { backStackEntry ->
            val route: Screen.Chat = backStackEntry.toRoute()
            onChatRoute(route.peerId, route.peerName)
        }

        composable<Screen.Settings> {
            onSettingsRoute()
        }

        composable<Screen.Developer> {
            onDeveloperRoute()
        }

        composable<Screen.RealDeviceTesting> {
            onRealDeviceTestingRoute()
        }
    }
}

@Composable
private fun MissingComposable() {
    Box(modifier = Modifier.fillMaxSize().background(Color.Red.copy(alpha = 0.2f)), contentAlignment = Alignment.Center) {
        Text("Missing route composable", color = Color.Red)
    }
}
