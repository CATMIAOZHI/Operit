package com.ai.assistance.operit.features.orbit

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class OrbitVaultBackupTest {
    private val text = """{"entries":[{"id":"a1","kind":"totp","site":"GitHub","secret":"JBSWY3DPEHPK3PXP"}]}"""

    @Test fun `opens with the right password only`() {
        val sealed = OrbitVaultBackup.seal(text, "correct horse".toCharArray(), iterations = 100_000)
        assertEquals(true, OrbitVaultBackup.isBackup(sealed))
        // The values never appear in the file as written.
        assertEquals(false, String(sealed).contains("JBSWY3DPEHPK3PXP"))
        assertEquals(text, OrbitVaultBackup.open(sealed, "correct horse".toCharArray()))
        assertThrows(OrbitVaultBackup.WrongPassword::class.java) { OrbitVaultBackup.open(sealed, "wrong horse".toCharArray()) }
    }

    @Test fun `a changed header is refused`() {
        val sealed = JSONObject(String(OrbitVaultBackup.seal(text, "correct horse".toCharArray(), iterations = 100_000)))
        // The count is bound to the data, so changing it cannot be used to open or weaken the file.
        val tampered = JSONObject(sealed.toString()).put("iterations", 100_001).toString().toByteArray()
        assertThrows(OrbitVaultBackup.WrongPassword::class.java) { OrbitVaultBackup.open(tampered, "correct horse".toCharArray()) }
        val weak = JSONObject(sealed.toString()).put("iterations", 10).toString().toByteArray()
        assertThrows(OrbitVaultBackup.NotBackup::class.java) { OrbitVaultBackup.open(weak, "correct horse".toCharArray()) }
        assertThrows(OrbitVaultBackup.NotBackup::class.java) { OrbitVaultBackup.open("{}".toByteArray(), "x".toCharArray()) }
        assertThrows(IllegalArgumentException::class.java) { OrbitVaultBackup.seal(text, "short".toCharArray()) }
    }
}
