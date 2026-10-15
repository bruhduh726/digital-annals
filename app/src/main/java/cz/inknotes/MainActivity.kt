package cz.inknotes

import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import cz.inknotes.live.LiveServer
import cz.inknotes.ui.AppRoot

class MainActivity : ComponentActivity() {

    /** System bars are hidden only on the drawing canvas. */
    private var immersive = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // PdfBox needs its resources (glyph lists, fonts) before parsing PDFs.
        PDFBoxResourceLoader.init(applicationContext)
        // PC live viewer over USB (adb forward); not reachable from the network.
        LiveServer.start(applicationContext)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                AppRoot(onImmersiveChanged = ::setCanvasImmersive, openRequest = intent?.getStringExtra(EXTRA_OPEN))
            }
        }
    }

    companion object {
        /** Vault-relative path of a note or PDF to open at start (`am start -e cz.inknotes.OPEN <path>`). */
        const val EXTRA_OPEN = "cz.inknotes.OPEN"
    }

    /** Diagnostics: some pen buttons arrive as key events instead of MotionEvent button states. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        Log.i("InkNotes", "key ${KeyEvent.keyCodeToString(event.keyCode)} action=${event.action} source=0x${event.source.toString(16)}")
        return super.dispatchKeyEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    private fun setCanvasImmersive(on: Boolean) {
        if (immersive == on) return
        immersive = on
        applyImmersive()
    }

    private fun applyImmersive() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            if (immersive) {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
}
