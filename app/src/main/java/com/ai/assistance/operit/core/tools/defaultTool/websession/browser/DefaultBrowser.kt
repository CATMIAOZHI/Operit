package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardBrowserSessionTools
import com.ai.assistance.operit.util.AppActivityTracker
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Whether the phone opens web links with Orbit, and asking for it. */
internal object DefaultBrowser {
    private const val TAG = "DefaultBrowser"
    private val _isDefault = MutableStateFlow(false)
    /** As of the last [refresh]. */
    val isDefault: StateFlow<Boolean> = _isDefault
    private val _declined = MutableStateFlow(false)
    /**
     * The system's question ended without a yes, or it no longer asks at all (it does not say
     * which): the next request opens the system's list instead.
     */
    val declined: StateFlow<Boolean> = _declined

    suspend fun refresh(context: Context): Boolean {
        val app = context.applicationContext
        val now = withContext(Dispatchers.IO) { runCatching { check(app) }.getOrDefault(false) }
        _isDefault.value = now
        if (now) _declined.value = false
        return now
    }

    internal fun notGranted() {
        _declined.value = true
    }

    private fun check(app: Context): Boolean {
        roles(app)?.let { return it.isRoleHeld(RoleManager.ROLE_BROWSER) }
        val link = Intent(Intent.ACTION_VIEW, Uri.parse("https://orbit-browser-check.invalid/"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        return app.packageManager.resolveActivity(link, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName == app.packageName
    }

    /** The system's roles when it has one for browsers (Android 10 and later). */
    private fun roles(context: Context): RoleManager? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return context.getSystemService(RoleManager::class.java)?.takeIf { it.isRoleAvailable(RoleManager.ROLE_BROWSER) }
    }

    /** The system's own question, or null to open its list: already the default, [declined], or an older phone. */
    internal suspend fun question(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || _declined.value) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                roles(context)?.takeIf { !it.isRoleHeld(RoleManager.ROLE_BROWSER) }
                    ?.createRequestRoleIntent(RoleManager.ROLE_BROWSER)
            }.getOrNull()
        }
    }

    /** Asks to become the default, or opens the system's list to choose (see [question]). */
    fun openRequest(context: Context) {
        val intent = Intent(context.applicationContext, DefaultBrowserRequestActivity::class.java)
        val from = AppActivityTracker.resumedActivity?.takeIf { !it.isFinishing && !it.isDestroyed }
        runCatching {
            if (from != null) from.startActivity(intent)
            else context.applicationContext.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { AppLogger.w(TAG, "Could not ask for the default browser: ${it.message}") }
    }
}

/** An invisible screen that puts the system's question and waits for its answer. */
class DefaultBrowserRequestActivity : ComponentActivity() {
    /** The system screen was opened: a rebuilt screen only waits for its answer. */
    private var opened = false
    /** The system answered, and whether it was its question: a screen rebuilt before closing goes on from here. */
    private var answeredAsked: Boolean? = null

    private val question = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { answered(asked = true) }
    private val settings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { answered(asked = false) }

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(loadedLanguageContext(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The floating browser covers everything: it steps aside while the system asks.
        StandardBrowserSessionTools.browserHost?.stepAsideForSystemScreen(true)
        opened = savedInstanceState?.getBoolean(STATE_OPENED) == true
        if (savedInstanceState?.containsKey(STATE_ANSWERED) == true) {
            answered(savedInstanceState.getBoolean(STATE_ANSWERED))
            return
        }
        if (opened) return
        lifecycleScope.launch {
            val ask = DefaultBrowser.question(this@DefaultBrowserRequestActivity)
            opened = true
            if (ask == null || runCatching { question.launch(ask) }.isFailure) openSettings()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_OPENED, opened)
        answeredAsked?.let { outState.putBoolean(STATE_ANSWERED, it) }
    }

    override fun onDestroy() {
        if (isFinishing) StandardBrowserSessionTools.browserHost?.stepAsideForSystemScreen(false)
        super.onDestroy()
    }

    private fun openSettings() {
        val shown = runCatching { settings.launch(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }.isSuccess
        if (!shown) {
            Toast.makeText(applicationContext, R.string.web_session_default_browser_unavailable, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun answered(asked: Boolean) {
        answeredAsked = asked
        lifecycleScope.launch {
            val before = DefaultBrowser.isDefault.value
            val now = DefaultBrowser.refresh(this@DefaultBrowserRequestActivity)
            if (now && !before) {
                Toast.makeText(applicationContext, R.string.web_session_default_browser_done, Toast.LENGTH_SHORT).show()
            } else if (!now && asked) {
                DefaultBrowser.notGranted()
            }
            finish()
        }
    }

    private companion object {
        const val STATE_OPENED = "opened"
        const val STATE_ANSWERED = "answered"
    }
}
