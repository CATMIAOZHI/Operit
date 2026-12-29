package com.ai.assistance.operit.data.updates

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.ai.assistance.operit.BuildConfig
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.updates.AppUpdateDownload.Phase
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** An update goes on without a page, says how it ended, and is kept until it is installed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppUpdateDownloadTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val prefs = app.getSharedPreferences("app_update_download", Context.MODE_PRIVATE)
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val state get() = AppUpdateDownload.state.value

    @After fun stop() = server.close()

    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!done()) {
            assertTrue(what, System.nanoTime() < end)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    /** Answers every request with a whole file that is no APK, once [open] lets it. */
    private fun serve(open: () -> Boolean) = thread(isDaemon = true) {
        while (true) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            thread(isDaemon = true) {
                runCatching {
                    socket.use {
                        val reader = it.getInputStream().bufferedReader()
                        while (!reader.readLine().isNullOrEmpty()) Unit
                        while (!open()) Thread.sleep(10)
                        it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\nnope".toByteArray())
                    }
                }
            }
        }
    }

    private fun keep(on: String) = File(app.cacheDir, "full_update/attempt_1/update.apk").apply {
        parentFile!!.mkdirs()
        writeText("apk")
        prefs.edit().putString("version", "9.9.9").putString("apk", path).putString("on", on).commit()
    }

    @Test fun itGoesOnByItselfAndKeepsOnlyWhatCanBeInstalled() {
        // Downloaded over another version than this one: installed since, so it goes.
        val old = keep(on = "0.0.1")
        AppUpdateDownload.restore(app)
        until("The old file stayed") { !old.exists() && prefs.all.isEmpty() }
        assertNull(state)

        var open = false
        serve { open }
        val url = "http://127.0.0.1:${server.localPort}/app.apk"
        val update = UpdateStatus.Available("9.9.9", "https://example.com", "", url)
        AppUpdateDownload.start(app, update, url)
        assertTrue(state!!.running)
        assertEquals(AppUpdateService::class.java.name, shadowOf(app).nextStartedService.component!!.className)

        // Cancelled, it leaves nothing behind that a later one could show.
        AppUpdateDownload.cancel(app)
        assertNull(state)

        // What came is not this app: it is not offered, and the user hears of it.
        AppUpdateDownload.start(app, update, url)
        // Something newer is no reason to stop it; a channel that has only older ones is.
        AppUpdateDownload.onChecked(app, update.copy(newVersion = "9.9.10"))
        assertTrue(state!!.running)
        AppUpdateDownload.onChecked(app, UpdateStatus.UpToDate)
        assertNull(state)
        AppUpdateDownload.start(app, update, url)
        open = true
        until("It did not end") { state?.phase == Phase.FAILED }
        assertEquals(app.getString(R.string.update_wrong_apk), state!!.message)
        until("The bad file stayed") { !File(app.cacheDir, "full_update").exists() }
        val told = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.single()
        assertEquals(app.getString(R.string.update_not_finished), shadowOf(told).contentTitle.toString())
        // Nor does it stand in the way of what the next check says.
        AppUpdateDownload.onChecked(app, UpdateStatus.UpToDate)
        assertNull(state)

        // Kept over a restart, until there is a newer one.
        val kept = keep(on = BuildConfig.VERSION_NAME)
        AppUpdateDownload.restore(app)
        until("It was not found again") { state?.phase == Phase.READY }
        AppUpdateDownload.onChecked(app, update)
        AppUpdateDownload.onChecked(app, UpdateStatus.Error("offline"))
        assertTrue(AppUpdateDownload.has("9.9.9"))
        assertTrue(kept.exists())
        AppUpdateDownload.onChecked(app, update.copy(newVersion = "9.9.10"))
        until("The older one stayed") { !kept.exists() && prefs.all.isEmpty() }
        assertNull(state)

        // Damaged meanwhile, it never reaches the installer: it is downloaded again.
        found(update)
        val damaged = keep(on = BuildConfig.VERSION_NAME)
        AppUpdateDownload.restore(app)
        until("It was not found again") { state?.phase == Phase.READY }
        while (shadowOf(app).nextStartedService != null) Unit
        AppUpdateDownload.install(app)
        until("It was not downloaded again") { state?.phase == Phase.FAILED }
        assertFalse(damaged.exists())
        assertEquals(AppUpdateService::class.java.name, shadowOf(app).nextStartedService.component!!.className)
        AppUpdateDownload.cancel(app)
    }

    /** What the last check found. */
    @Suppress("UNCHECKED_CAST")
    private fun found(update: UpdateStatus) {
        val status = UpdateManager::class.java.getDeclaredField("_updateStatus").apply { isAccessible = true }
            .get(UpdateManager.getInstance(app)) as MutableLiveData<UpdateStatus>
        status.value = update
    }
}
