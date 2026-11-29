package dev.opencode.mobile.engine

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BoundedLogFileTest {
    private lateinit var directory: File
    private lateinit var log: File
    private lateinit var writer: BoundedLogFile

    @BeforeTest
    fun setUp() {
        directory = Files.createTempDirectory("bounded-log").toFile()
        log = File(directory, "engine.log")
        writer = BoundedLogFile(log, maxBytes = 64)
    }

    @AfterTest
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun `log stays bounded while preserving the newest tail`() {
        writer.append("A".repeat(48).toByteArray())
        writer.append("B".repeat(48).toByteArray())

        assertTrue(log.length() <= 64L)
        assertEquals("B".repeat(32), log.readText())

        writer.append("C".repeat(40).toByteArray())

        assertTrue(log.length() <= 64L)
        assertEquals("C".repeat(32), log.readText())
    }

    @Test
    fun `text and byte appends share the same size limit`() {
        writer.appendLine("first")
        writer.append("x".repeat(100).toByteArray())

        assertTrue(log.length() <= 64L)
        assertEquals("x".repeat(32), log.readText())
    }

    @Test
    fun `short logs are appended without truncation`() {
        writer.appendLine("engine started")
        writer.append("ready".toByteArray())

        assertEquals("engine started\nready", log.readText())
    }
}
