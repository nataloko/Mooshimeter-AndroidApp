package com.mooshim.mooshimeter.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView

/**
 * Holds the screen awake while this composition is active.
 *
 * Replaces `FLAG_KEEP_SCREEN_ON` set in onResume and cleared in onPause
 * (legacy-app DeviceActivity.java:161, :181), which leaked the flag whenever the activity was
 * destroyed by a route other than onPause.
 */
@Composable
fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}
