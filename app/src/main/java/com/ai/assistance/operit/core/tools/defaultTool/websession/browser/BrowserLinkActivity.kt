package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.application.OperitApplication
import com.ai.assistance.operit.features.orbit.OrbitBrowserWatch
import com.ai.assistance.operit.features.orbit.OrbitPermissionCards
import com.ai.assistance.operit.ui.main.MainActivity
import com.ai.assistance.operit.ui.theme.OperitTheme
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Takes a web link from another app and opens it in a new tab of the user's own browser window,
 * then goes. It only shows while the app starts, or to ask for the permission the browser needs.
 */
class BrowserLinkActivity : ComponentActivity() {
    private lateinit var container: FrameLayout
    private var opening: Job? = null
    /** The last link handed over; kept with the screen, which a rebuild gives back its first intent. */
    private var url: String? = null
    /** The browser may not show yet: the user is asked for the overlay permission. */
    private var asking by mutableStateOf(false)
    private var dialogShown = false

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(loadedLanguageContext(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        container = FrameLayout(this)
        setContentView(container)
        // It closes once the link is open, so a rebuilt screen still has its link to open.
        url = savedInstanceState?.getString(STATE_URL) ?: webAddress(intent?.data)
        openLink()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        url = webAddress(intent.data) ?: url
        openLink()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_URL, url)
    }

    override fun onResume() {
        super.onResume()
        // Back from the system settings with the permission allowed.
        if (asking && Settings.canDrawOverlays(this)) openLink()
    }

    private fun openLink() {
        opening?.cancel()
        asking = false
        val url = url
        if (url == null) {
            finish()
            return
        }
        opening = lifecycleScope.launch {
            val spinner = launch { showSpinnerLater() }
            try {
                val started = withContext(Dispatchers.IO) { OperitApplication.initializeMainApplication(applicationContext) }
                if (started != OperitApplication.MainApplicationInitResult.Initialized) {
                    // The app is moving or repairing its data: its main screen says so.
                    startActivity(Intent(this@BrowserLinkActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    finish()
                    return@launch
                }
                if (!Settings.canDrawOverlays(this@BrowserLinkActivity)) {
                    ask()
                    return@launch
                }
                // Left meanwhile (home, another app): the page waits until the user comes back.
                OrbitBrowserWatch.openLink(this@BrowserLinkActivity, url) { withResumed { } }
                finish()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("BrowserLinkActivity", "Could not open a link from another app", e)
                Toast.makeText(applicationContext, R.string.web_session_link_failed, Toast.LENGTH_LONG).show()
                finish()
            } finally {
                spinner.cancel()
            }
        }
    }

    /** Only when opening takes a moment, so a quick one never flashes it. */
    private suspend fun showSpinnerLater() {
        delay(SPINNER_DELAY_MS)
        val spinner = ProgressBar(this)
        val size = (40 * resources.displayMetrics.density).toInt()
        container.addView(spinner, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        try {
            kotlinx.coroutines.awaitCancellation()
        } finally {
            // Closing, it stays until the browser window covers it.
            if (!isFinishing) container.removeView(spinner)
        }
    }

    private fun ask() {
        asking = true
        if (dialogShown) return
        dialogShown = true
        container.addView(ComposeView(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            setContent {
                OperitTheme(updateSystemBars = false) {
                    if (asking) {
                        AlertDialog(
                            onDismissRequest = ::finish,
                            properties = DialogProperties(dismissOnClickOutside = false),
                            title = { Text(stringResource(R.string.web_session_link_overlay_title)) },
                            text = { Text(stringResource(R.string.web_session_link_overlay_body)) },
                            confirmButton = {
                                TextButton(onClick = ::allow) { Text(stringResource(R.string.web_session_link_overlay_allow)) }
                            },
                            dismissButton = { TextButton(onClick = ::finish) { Text(stringResource(R.string.cancel)) } },
                        )
                    }
                }
            }
        })
    }

    private fun allow() {
        if (Settings.canDrawOverlays(this)) {
            openLink()
        } else if (!OrbitPermissionCards.openSettings(this, OrbitPermissionCards.OVERLAY)) {
            Toast.makeText(this, R.string.orbit_browser_overlay_required, Toast.LENGTH_LONG).show()
        }
    }

    internal companion object {
        private const val SPINNER_DELAY_MS = 500L
        private const val STATE_URL = "url"

        /** The address to open, or null for anything but a web page with a host. */
        fun webAddress(uri: Uri?): String? {
            val link = uri?.normalizeScheme() ?: return null
            if (link.scheme != "http" && link.scheme != "https") return null
            return link.toString().takeIf { !link.host.isNullOrBlank() }
        }
    }
}
