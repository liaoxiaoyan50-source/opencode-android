package dev.opencode.mobile.engine

/** Execution style for the native Ubuntu console. This is independent from the background web engine. */
enum class NativeConsoleMode { PROOT, CHROOT }

data class ChrootCapabilities(
    val isRoot: Boolean,
    val hasUnshare: Boolean,
    val hasMount: Boolean,
    val hasChroot: Boolean,
) {
    val available: Boolean get() = isRoot && hasUnshare && hasMount && hasChroot
}

/**
 * Builds commands for the foreground native console only.
 *
 * These commands must never be reused for the background OpenCode HTTP service.
 */
object NativeConsoleCommand {
    fun parseChrootCapabilities(exitCode: Int, output: String): ChrootCapabilities =
        ChrootCapabilities(false, false, false, false)

    fun buildProotCommand(
        nativeDir: String,
        rootfs: String,
        workspace: String,
        authDir: String,
        execMode: ExecMode,
        rows: Int = 24,
        columns: Int = 80,
    ): List<String> = emptyList()

    fun buildChrootCommand(
        rootfs: String,
        workspace: String,
        authDir: String,
        rows: Int = 24,
        columns: Int = 80,
    ): List<String> = emptyList()

    internal fun shellQuote(value: String): String = "'$value'"
}
