package com.vtuli8709.nookstead.mobile

import android.app.PictureInPictureParams
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** A link delivered to the activity; [id] makes repeated identical shares distinct. */
data class IncomingLink(val text: String, val id: Long)

class MainActivity : ComponentActivity() {
    // A nookstead:// link or shared text delivered to the app. The id changes
    // on every intent so sharing the same link twice still triggers handling.
    private var incoming by mutableStateOf<IncomingLink?>(null)
    private var incomingCounter = 0L

    /** True while a video is on screen; pressing Home then shrinks it to PiP. */
    var pipWanted = false

    /** Observable PiP state, so the player can strip its overlay there. */
    var inPipState by mutableStateOf(false)
        private set

    val pipSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

    val inPip: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Draw edge to edge, then hide the status/navigation bars on every
        // screen: the app should own the whole display, with no battery,
        // clock or signal icons over it.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        applyImmersive()
        incoming = readIncoming(intent)?.let { IncomingLink(it, ++incomingCounter) }
        setContent {
            NooksteadApp(incoming)
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersive()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The system can bring the bars back after the notification shade,
        // lock screen or recents; hide them again whenever we regain focus.
        if (hasFocus) applyImmersive()
    }

    /** Full-screen immersive mode; a swipe from the edge shows the bars briefly. */
    private fun applyImmersive() {
        if (inPip) return
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        incoming = readIncoming(intent)?.let { IncomingLink(it, ++incomingCounter) }
    }

    private fun readIncoming(intent: Intent?): String? {
        if (intent == null) return null
        val action = intent.action
        if (Intent.ACTION_SEND == action) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
            if (text.isNotEmpty()) return text
        }
        return intent.data?.toString()
    }

    override fun onUserLeaveHint() {
        if (pipWanted) enterPip()
        super.onUserLeaveHint()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPipState = isInPictureInPictureMode
        if (!isInPictureInPictureMode) applyImmersive()
    }

    /** Shrinks the playing video into the system PiP window (Android 8+). */
    fun enterPip(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return try {
            enterPictureInPictureMode(
                PictureInPictureParams.Builder()
                    // Without an aspect ratio the system can shrink it to a
                    // tiny square; 16:9 matches the video.
                    .setAspectRatio(Rational(16, 9))
                    .build()
            )
        } catch (_: Exception) {
            false
        }
    }
}

/** The MainActivity hosting this context, if any. */
fun Context.findActivity(): MainActivity? {
    var ctx: Context = this
    while (ctx is ContextWrapper) {
        if (ctx is MainActivity) return ctx
        ctx = ctx.baseContext
    }
    return null
}
