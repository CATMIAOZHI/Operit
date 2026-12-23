package com.ai.assistance.operit.features.orbit

/**
 * Reads the passwords out of a CSV export from another password manager: Chrome, Google Password
 * Manager and Edge (`name,url,username,password`), Bitwarden (`login_uri,login_username,login_password`,
 * logins only), 1Password (`Title,Url,Username,Password`) and Safari (`Title,URL,Username,Password`).
 * A login's note comes along; other columns (one-time codes) are left out. Rows are read one at a time, so a large file
 * never holds more than one row besides the logins found.
 */
internal object OrbitPasswordCsv {
    /** Most logins one file may hold; far more than the vault does, since some may be saved already. */
    const val MAX_LOGINS = OrbitVault.MAX_FOUND
    /** Cells past this many in a row are not read. */
    private const val MAX_CELLS = 64

    /**
     * What the file held: its [logins], and rows that are not logins or lack an address or password.
     * [longNotes] logins had a note too long to keep, and come without it.
     */
    data class Parsed(val logins: List<OrbitVault.UserLogin>, val skipped: Int, val longNotes: Int = 0)

    /** Not a password export, or a broken one (a quote left open). */
    class NotPasswords : IllegalArgumentException("Not a password export")
    /** More than [MAX_LOGINS] logins. */
    class TooMany : IllegalArgumentException("Too many logins")

    private val URL = listOf("url", "login_uri", "website", "web site", "login url")
    private val USER = listOf("username", "login_username", "user name", "login", "email")
    private val PASSWORD = listOf("password", "login_password")
    private val NOTE = listOf("note", "notes")

    fun parse(text: String): Parsed {
        var url = -1
        var password = -1
        var user: Int? = null
        var note: Int? = null
        var type: Int? = null
        var header = true
        val logins = mutableListOf<OrbitVault.UserLogin>()
        var skipped = 0
        var longNotes = 0
        rows(text.removePrefix("\uFEFF")) { row ->
            if (header) {
                header = false
                val names = row.map { it.trim().lowercase() }
                fun column(options: List<String>) = options.firstNotNullOfOrNull { name -> names.indexOf(name).takeIf { it >= 0 } }
                url = column(URL) ?: throw NotPasswords()
                password = column(PASSWORD) ?: throw NotPasswords()
                user = column(USER)
                note = column(NOTE)
                // Bitwarden puts cards, notes and identities in the same file.
                type = names.indexOf("type").takeIf { it >= 0 && "login_uri" in names }
                return@rows
            }
            if (row.all { it.isBlank() }) return@rows
            // Bitwarden and 1Password may list several addresses; the first is the login's site.
            val address = row.getOrNull(url).orEmpty().trim().substringBefore(',').substringBefore('\n').trim()
            val secret = row.getOrNull(password).orEmpty()
            val kind = type?.let { row.getOrNull(it).orEmpty().trim() }
            // An app's login (android://…) or a row without a password cannot be used as a website login.
            if ((kind != null && !kind.equals("login", true)) || OrbitVault.loginSite(address) == null || secret.isEmpty()) {
                skipped++
                return@rows
            }
            if (logins.size >= MAX_LOGINS) throw TooMany()
            var written = note?.let { row.getOrNull(it) }.orEmpty().trim()
            if (written.length > OrbitVault.MAX_NOTE) {
                written = ""
                longNotes++
            }
            logins += OrbitVault.UserLogin(address, user?.let { row.getOrNull(it) }.orEmpty().trim(), secret, written)
        }
        if (header) throw NotPasswords()
        return Parsed(logins, skipped, longNotes)
    }

    /**
     * RFC 4180, one row at a time: quoted fields may hold commas, line breaks and doubled quotes. A
     * quote left open, or one in the middle of an unquoted field, makes the file [NotPasswords]
     * rather than run a password into the rows after it.
     */
    internal fun rows(text: String, onRow: (List<String>) -> Unit) {
        val row = ArrayList<String>()
        val field = StringBuilder()
        var quoted = false
        // The field was quoted and its closing quote seen: only a comma or a line end may follow.
        var closed = false
        fun endField() {
            if (row.size < MAX_CELLS) row += field.toString()
            field.setLength(0)
            closed = false
        }
        fun endRow() {
            endField()
            onRow(row.toList())
            row.clear()
        }
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') {
                        field.append('"')
                        i++
                    } else {
                        quoted = false
                        closed = true
                    }
                } else field.append(c)
            } else when (c) {
                ',' -> endField()
                '\r', '\n' -> {
                    if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                    endRow()
                }
                '"' -> if (field.isEmpty() && !closed) quoted = true else throw NotPasswords()
                else -> if (closed) throw NotPasswords() else field.append(c)
            }
            i++
        }
        if (quoted) throw NotPasswords()
        if (field.isNotEmpty() || row.isNotEmpty() || closed) endRow()
    }
}
