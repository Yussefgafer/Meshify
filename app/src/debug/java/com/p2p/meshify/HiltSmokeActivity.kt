package com.p2p.meshify

import androidx.activity.ComponentActivity
import com.p2p.meshify.domain.repository.ISettingsRepository
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** Minimal entry point used to prove activity injection without starting production app services. */
@AndroidEntryPoint
class HiltSmokeActivity : ComponentActivity() {
    @Inject
    lateinit var settingsRepository: ISettingsRepository
}
