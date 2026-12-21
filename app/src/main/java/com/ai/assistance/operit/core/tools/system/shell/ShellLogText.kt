package com.ai.assistance.operit.core.tools.system.shell

/** What typed text a command carries (`input text ...`) stays out of the logs; the rest is kept. */
private val typedText = Regex("""(\binput\s+(?:-d\s+\d+\s+)?text\s+).*""", RegexOption.DOT_MATCHES_ALL)

internal fun loggable(command: String): String = typedText.replace(command) { it.groupValues[1] + "<typed text>" }
