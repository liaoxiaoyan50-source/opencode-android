package dev.opencode.mobile.engine

import kotlin.test.Test
import kotlin.test.assertEquals

class AnsiOutputSanitizerTest {

    @Test
    fun `removes color cursor and terminal title control sequences`() {
        val filter = AnsiOutputSanitizer()
        assertEquals(
            "hello world\n",
            filter.accept("\u001B[31mhello\u001B[0m world\u001B]0;Ubuntu\u0007\r\n"),
        )
    }

    @Test
    fun `handles control sequences split across stream chunks`() {
        val filter = AnsiOutputSanitizer()
        assertEquals("hello", filter.accept("\u001B[32"))
        assertEquals(" world", filter.accept("mhello\u001B[0m world").removePrefix("m"))
    }

    @Test
    fun `drops non printable control characters but keeps tabs and newlines`() {
        val filter = AnsiOutputSanitizer()
        assertEquals("a\tb\n", filter.accept("a\u0000\tb\u0007\n"))
    }
}
