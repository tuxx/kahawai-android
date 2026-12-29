package com.kolktech.kahawai.ui.player

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Window
import com.kolktech.kahawai.playback.DisplayRate
import com.kolktech.kahawai.playback.matchingRate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "DisplayRateMatcher"

/// Asks for the display to suit a [fps] video (null: rate unknown).
/// [settled] completes once the picture may start.
internal class DisplayRateRequest(val fps: Double?) {
    val settled = CompletableDeferred<Unit>()
}

/// Runs the TV at a refresh rate that suits the video for as long as a
/// player is on screen. The resolution stays what it is.
///
/// Belongs to the activity rather than to a player screen: going to the
/// next episode replaces one player screen with another, and going back to
/// the menu's rate in between would blank the TV twice.
internal class DisplayRateMatcher(private val window: Window) {
    private val displays = window.context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val handler = Handler(Looper.getMainLooper())
    private val restore = Runnable { prefer(0) }
    private var players = 0
    /// What the display ran at before it was first switched.
    private var menuModeId = 0

    fun enter() {
        players++
        handler.removeCallbacks(restore)
    }

    fun leave() {
        if (--players == 0) handler.postDelayed(restore, NEXT_PLAYER_MS)
    }

    /// Returns when the TV is showing the rate that suits [fps], at once if
    /// it already is. With no suitable rate it goes back to the menu's.
    suspend fun match(fps: Double?) {
        val display = displays.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val mode = display.mode
        if (window.attributes.preferredDisplayModeId == 0) menuModeId = mode.modeId
        val rates = display.supportedModes
            .filter { it.physicalWidth == mode.physicalWidth && it.physicalHeight == mode.physicalHeight }
            .map { DisplayRate(it.modeId, it.refreshRate) }
        val match = fps?.let { matchingRate(it, DisplayRate(mode.modeId, mode.refreshRate), rates) }
        val targetId = match?.modeId ?: menuModeId
        Log.i(TAG, "video $fps fps, display ${mode.refreshRate} Hz -> ${match?.let { "${it.hz} Hz" } ?: "no match"}")
        if (match == null && window.attributes.preferredDisplayModeId == 0) return

        val switched = CompletableDeferred<Unit>()
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == display.displayId && display.mode.modeId == targetId) switched.complete(Unit)
            }
        }
        displays.registerDisplayListener(listener, handler)
        try {
            prefer(match?.modeId ?: 0)
            if (mode.modeId == targetId) return
            if (withTimeoutOrNull(SWITCH_TIMEOUT_MS) { switched.await() } == null) {
                Log.w(TAG, "display did not switch, still at ${display.mode.refreshRate} Hz")
            } else {
                delay(TV_SETTLES_MS)
            }
        } finally {
            displays.unregisterDisplayListener(listener)
        }
    }

    private fun prefer(modeId: Int) {
        if (window.attributes.preferredDisplayModeId == modeId) return
        window.attributes = window.attributes.apply { preferredDisplayModeId = modeId }
    }

    internal companion object {
        /// Longer than one player screen takes to replace another.
        private const val NEXT_PLAYER_MS = 500L
        private const val SWITCH_TIMEOUT_MS = 3_000L

        /// Android reports the switch when it has changed its output; the TV
        /// stays black a while longer.
        private const val TV_SETTLES_MS = 1_500L

        /// The most [match] can take, with room to spare.
        const val MATCH_TIMEOUT_MS = 6_000L
    }
}
