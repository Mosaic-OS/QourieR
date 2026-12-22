package app.mosaicos.qourier.ui

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView

/**
 * What a broadcast switches the screen to: the highest refresh rate at the current resolution.
 * Some screens are only that fast at a lower resolution, which would cost the codes their pixels.
 */
internal fun Display.fastestMode(): Display.Mode {
    val current = mode
    return supportedModes
        .filter {
            it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
        }
        .maxByOrNull { it.refreshRate }
        ?: current
}

/** True if the screen, not just this app's window, is wider than it is tall right now. */
internal fun isScreenWide(context: Context): Boolean {
    val windows = context.getSystemService(WindowManager::class.java)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        return windows.maximumWindowMetrics.bounds.run { width() > height() }
    }
    val size = Point()
    @Suppress("DEPRECATION")
    windows.defaultDisplay.getRealSize(size)
    return size.x > size.y
}

/** The refresh rate a broadcast would run at. Follows the screen when that changes. */
@Composable
internal fun broadcastRefreshRate(): Float {
    val view = LocalView.current
    val context = LocalContext.current
    fun read(): Float = view.display?.fastestMode()?.refreshRate ?: 60f

    // The configuration is a key because the window can also move to another screen.
    var rate by remember(view, LocalConfiguration.current) { mutableFloatStateOf(read()) }
    DisposableEffect(view, LocalConfiguration.current) {
        val displays = context.getSystemService(DisplayManager::class.java)
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                rate = read()
            }
        }
        displays.registerDisplayListener(listener, null)
        onDispose { displays.unregisterDisplayListener(listener) }
    }
    return rate
}
