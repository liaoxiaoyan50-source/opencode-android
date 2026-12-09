package dev.opencode.mobile.engine

/**
 * Incremental ANSI/OSC control-sequence filter for the basic text console.
 *
 * It keeps ordinary shell output readable in Compose. Full-screen TUIs are better used through
 * the official OpenCode Web UI; cursor-addressing sequences are intentionally not rendered here.
 */
internal class AnsiOutputSanitizer {
    private enum class State { TEXT, ESCAPE, CSI, OSC, OSC_ESCAPE }

    private var state = State.TEXT
    private var previousWasCarriageReturn = false

    fun accept(input: String): String {
        val result = StringBuilder(input.length)
        input.forEach { character ->
            when (state) {
                State.TEXT -> when {
                    character == '\u001B' -> state = State.ESCAPE
                    character == '\r' -> {
                        result.append('\n')
                        previousWasCarriageReturn = true
                    }
                    character == '\n' && previousWasCarriageReturn -> {
                        previousWasCarriageReturn = false
                    }
                    else -> {
                        previousWasCarriageReturn = false
                        if (character == '\n' || character == '\t' || character >= ' ') {
                            result.append(character)
                        }
                    }
                }
                State.ESCAPE -> state = when (character) {
                    '[' -> State.CSI
                    ']' -> State.OSC
                    else -> State.TEXT
                }
                State.CSI -> if (character in '@'..'~') state = State.TEXT
                State.OSC -> when (character) {
                    '\u0007' -> state = State.TEXT
                    '\u001B' -> state = State.OSC_ESCAPE
                }
                State.OSC_ESCAPE -> state = if (character == '\\') State.TEXT else State.OSC
            }
        }
        return result.toString()
    }
}
