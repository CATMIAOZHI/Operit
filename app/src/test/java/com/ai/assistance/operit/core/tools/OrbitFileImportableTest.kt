package com.ai.assistance.operit.core.tools

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OrbitFileImportableTest {
    private val context: Application get() = ApplicationProvider.getApplicationContext()

    private fun file(dir: File, name: String) = File(dir, name).apply { parentFile?.mkdirs(); writeText("x") }

    @Test fun phoneStorageAndTheAppsOwnFilesCanBeImported() {
        val download = file(File(context.getExternalFilesDir(null)!!.parentFile, "Download"), "report.pdf")
        val own = file(context.filesDir, "terminal/out.txt")
        assertEquals(download.canonicalPath, OrbitFileTools.importable(context, download.path).canonicalPath)
        assertEquals(own.canonicalPath, OrbitFileTools.importable(context, "file://${own.path}").canonicalPath)
    }

    @Test fun theAppsPrivateDataCannotBeImported() {
        val database = file(File(context.dataDir, "databases"), "app_database")
        val settings = file(File(context.dataDir, "shared_prefs"), "secrets.xml")
        // Inside the open files folder, the saved settings and signing keys stay closed too.
        val saved = file(File(context.filesDir, "datastore"), "external_http.preferences_pb")
        val keystore = file(context.filesDir, "pkcs12.keystore")
        assertThrows(IllegalArgumentException::class.java) { OrbitFileTools.importable(context, database.path) }
        assertThrows(IllegalArgumentException::class.java) { OrbitFileTools.importable(context, settings.path) }
        assertThrows(IllegalArgumentException::class.java) { OrbitFileTools.importable(context, saved.path) }
        assertThrows(IllegalArgumentException::class.java) { OrbitFileTools.importable(context, keystore.path) }
    }

    @Test fun aContentAddressOrAPartialPathSaysWhatToGiveInstead() {
        val content = assertThrows(IllegalArgumentException::class.java) {
            OrbitFileTools.importable(context, "content://media/external/images/media/12")
        }
        assertTrue(content.message.orEmpty().contains("Save it as a file first"))
        val relative = assertThrows(IllegalArgumentException::class.java) { OrbitFileTools.importable(context, "Download/a.pdf") }
        assertTrue(relative.message.orEmpty().contains("full path"))
    }

    @Test fun aReadableFileOutsideTheAppAndThePhonesStorageCannotBeImported() {
        // Stands for /system and the like: readable, but neither the app's nor the phone's storage.
        val outside = File(System.getProperty("java.io.tmpdir"), "orbit-import-outside-${System.nanoTime()}.txt")
            .apply { writeText("x"); deleteOnExit() }
        val error = assertThrows(IllegalArgumentException::class.java) { OrbitFileTools.importable(context, outside.path) }
        assertTrue(error.message.orEmpty().contains("system file"))
    }

    @Test fun aLinkIsJudgedByWhereItLeads() {
        val secret = file(File(context.dataDir, "databases"), "chats.db")
        val link = File(context.filesDir, "looks-fine.txt").toPath()
        java.nio.file.Files.deleteIfExists(link)
        // Windows without developer mode cannot make links; the check is then left to CI (Linux).
        val made = runCatching { java.nio.file.Files.createSymbolicLink(link, secret.toPath()) }.isSuccess
        org.junit.Assume.assumeTrue(made)
        assertThrows(IllegalArgumentException::class.java) { OrbitFileTools.importable(context, link.toString()) }
    }
}
