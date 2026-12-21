package com.ai.assistance.operit.features.orbit.credentials

import android.app.assist.AssistStructure
import android.os.Build
import android.text.InputType
import android.view.View
import android.view.autofill.AutofillId

/**
 * The sign-in boxes on a screen the phone asks Orbit to fill or save: the user name box, the
 * password box, and the web page they are on (only believed from a trusted browser).
 */
internal class OrbitAutofillForm(
    val username: AutofillId?,
    val password: AutofillId,
    val webDomain: String?,
    /** Null when the browser did not say; a browser page is then not filled (https is required). */
    val webScheme: String?,
) {
    private enum class Kind { USER, PASSWORD, TEXT, OTHER }

    /** A box found on the screen, with the page and window it sits in. */
    private class Field(val id: AutofillId, val kind: Kind, val domain: String?, val scheme: String?, val window: Int)

    private class Visit(val node: AssistStructure.ViewNode, val domain: String?, val scheme: String?, val window: Int)

    companion object {
        private val PASSWORD_HINTS = setOf("password", "current-password", "new-password")
        private val USER_HINTS = setOf("username", "emailaddress", "email", "phonenumber", "phone", "tel")
        private val CODE_HINTS = listOf("otp", "one-time-code", "smsotpcode", "2fa", "cc-", "creditcard", "postal")
        /** Screens bigger than this are not read through (a sign-in form is far smaller). */
        private const val MAX_NODES = 5000

        /** Reads the screen in order, without recursion; a screen past [MAX_NODES] is not read at all. */
        fun of(structure: AssistStructure): OrbitAutofillForm? {
            val fields = mutableListOf<Field>()
            val stack = ArrayDeque<Visit>()
            if (structure.windowNodeCount > MAX_NODES) return null
            for (i in structure.windowNodeCount - 1 downTo 0) stack.addLast(Visit(structure.getWindowNodeAt(i).rootViewNode, null, null, i))
            var queued = structure.windowNodeCount
            while (stack.isNotEmpty()) {
                val visit = stack.removeLast()
                val node = visit.node
                val ownDomain = node.webDomain?.takeIf { it.isNotEmpty() }
                val ownScheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) node.webScheme else null
                // A part that names its own page takes only its own scheme, never the page around it.
                val domain = ownDomain ?: visit.domain
                val scheme = if (ownDomain != null) ownScheme else ownScheme ?: visit.scheme
                val id = node.autofillId
                if (id != null && node.autofillType == View.AUTOFILL_TYPE_TEXT && node.visibility == View.VISIBLE) {
                    val kind = kindOf(node)
                    if (kind != Kind.OTHER) fields += Field(id, kind, domain?.lowercase(), scheme?.lowercase(), visit.window)
                }
                queued += node.childCount
                if (queued > MAX_NODES) return null
                for (i in node.childCount - 1 downTo 0) stack.addLast(Visit(node.getChildAt(i), domain, scheme, visit.window))
            }
            val passwordIndex = fields.indexOfFirst { it.kind == Kind.PASSWORD }.takeIf { it >= 0 } ?: return null
            val password = fields[passwordIndex]
            // The user name box comes from the same window and page as the password, never from another one.
            val near = fields.filter { it.window == password.window && it.domain == password.domain && it.scheme == password.scheme }
            val user = near.firstOrNull { it.kind == Kind.USER }?.id
                ?: fields.take(passwordIndex).lastOrNull { it.kind == Kind.TEXT && it in near }?.id
            return OrbitAutofillForm(user, password.id, password.domain, password.scheme)
        }

        private fun kindOf(node: AssistStructure.ViewNode): Kind {
            val hints = node.autofillHints.orEmpty().map { it.lowercase() }
            val html = node.htmlInfo?.attributes.orEmpty().associate { it.first.lowercase() to it.second.orEmpty().lowercase() }
            val autocomplete = html["autocomplete"].orEmpty()
            val htmlType = html["type"].orEmpty()
            val words = (hints + autocomplete + listOfNotNull(node.idEntry?.lowercase(), html["name"], html["id"])).joinToString(" ")
            if (CODE_HINTS.any { words.contains(it) }) return Kind.OTHER
            if (htmlType in setOf("hidden", "submit", "button", "checkbox", "radio", "search")) return Kind.OTHER
            val inputClass = node.inputType and InputType.TYPE_MASK_CLASS
            val variation = node.inputType and InputType.TYPE_MASK_VARIATION
            val passwordInput = inputClass == InputType.TYPE_CLASS_TEXT && variation in setOf(
                InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD) ||
                inputClass == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            if (htmlType == "password" || passwordInput || hints.any { it in PASSWORD_HINTS } ||
                autocomplete.split(' ').any { it in PASSWORD_HINTS }) return Kind.PASSWORD
            val emailInput = inputClass == InputType.TYPE_CLASS_TEXT && variation in setOf(
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS)
            if (htmlType == "email" || emailInput || hints.any { it in USER_HINTS } ||
                autocomplete.split(' ').any { it == "username" || it == "email" }) return Kind.USER
            return if (inputClass == InputType.TYPE_CLASS_TEXT || htmlType == "text" || htmlType == "tel") Kind.TEXT else Kind.OTHER
        }

        /** The text typed in [id] on [structure]; null when it is not there or the screen is too big to read. */
        fun valueOf(structure: AssistStructure, id: AutofillId?): String? {
            if (id == null) return null
            val stack = ArrayDeque<AssistStructure.ViewNode>()
            for (i in 0 until structure.windowNodeCount) stack.addLast(structure.getWindowNodeAt(i).rootViewNode)
            var queued = structure.windowNodeCount
            while (stack.isNotEmpty() && queued <= MAX_NODES) {
                val node = stack.removeLast()
                if (node.autofillId == id) return node.autofillValue?.takeIf { it.isText }?.textValue?.toString()
                queued += node.childCount
                if (queued > MAX_NODES) return null
                for (i in 0 until node.childCount) stack.addLast(node.getChildAt(i))
            }
            return null
        }
    }
}
