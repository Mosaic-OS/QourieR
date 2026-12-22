package app.mosaicos.qourier

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.mosaicos.qourier.ui.HomeScreen
import app.mosaicos.qourier.ui.QourieRTheme
import app.mosaicos.qourier.ui.ReceiveScreen
import app.mosaicos.qourier.ui.SendScreen
import app.mosaicos.qourier.ui.fastestMode

private enum class Screen { Home, Send, Receive }

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val sharedUri = extractSharedUri(intent)

        setContent {
            QourieRTheme {
                var screen by remember {
                    mutableStateOf(if (sharedUri != null) Screen.Send else Screen.Home)
                }

                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    Root(
                        screen = screen,
                        sharedUri = sharedUri,
                        onScreen = { screen = it }
                    )
                }
            }
        }
    }

    @Composable
    private fun Root(screen: Screen, sharedUri: Uri?, onScreen: (Screen) -> Unit) {
        BackHandler(enabled = screen != Screen.Home) { onScreen(Screen.Home) }

        when (screen) {
            Screen.Home -> HomeScreen(
                onSend = { onScreen(Screen.Send) },
                onReceive = { onScreen(Screen.Receive) }
            )

            Screen.Send -> SendScreen(
                initialUri = sharedUri,
                onBack = { onScreen(Screen.Home) },
                keepScreenAwake = ::keepScreenAwake,
                setBroadcastMode = ::setBroadcastMode
            )

            Screen.Receive -> ReceiveScreen(
                onBack = { onScreen(Screen.Home) },
                keepScreenAwake = ::keepScreenAwake
            )
        }
    }

    private fun keepScreenAwake(on: Boolean) {
        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /**
     * Everything the sending screen needs while it broadcasts:
     *
     *  - Full brightness. A dim screen is the single most common cause of a stalled transfer --
     *    the camera needs contrast between dark and light modules far more than resolution.
     *  - The fastest refresh rate the panel offers. The stream holds each code for two refreshes,
     *    so a 120 Hz mode doubles the code rate over 60 Hz. Adaptive-refresh phones otherwise
     *    tend to sit at 60 Hz for content they consider static.
     *  - System bars hidden, so the codes get the whole screen and their modules get bigger.
     */
    private fun setBroadcastMode(on: Boolean) {
        val params = window.attributes
        params.screenBrightness = if (on) {
            1.0f
        } else {
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        params.preferredDisplayModeId = if (on) currentDisplay()?.fastestMode()?.modeId ?: 0 else 0
        window.attributes = params

        val bars = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            bars.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun currentDisplay(): Display? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        }

    @Suppress("DEPRECATION")
    private fun extractSharedUri(intent: Intent?): Uri? {
        if (intent == null || intent.action != Intent.ACTION_SEND) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
        }
    }
}
