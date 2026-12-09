package dev.opencode.mobile.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs inside the target application process. ADB's x86_64 shell cannot be used
 * to prove execution of an ARM64 APK binary on a translated Android app process.
 */
@RunWith(AndroidJUnit4::class)
class ProotRuntimeSmokeTest {

    @Test
    fun appProcessCanExecuteProotAndItsExternalLoader() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val proot = File(nativeDir, "libproot.so")
        val loader = File(nativeDir, "libproot-loader.so")

        println("NATIVE_LIBRARY_DIR=${nativeDir.absolutePath}")
        println("PROOT_BINARY=${proot.absolutePath}")
        println("PROOT_LOADER=${loader.absolutePath}")

        assertTrue("applicationInfo.nativeLibraryDir does not exist: $nativeDir", nativeDir.isDirectory)
        assertTrue("libproot.so is missing: $proot", proot.isFile && proot.canRead())
        assertTrue("libproot.so is not executable: $proot", proot.canExecute())
        assertTrue("libproot-loader.so is missing: $loader", loader.isFile && loader.canRead())
        assertTrue("libproot-loader.so is not executable: $loader", loader.canExecute())

        val tempDir = File(context.cacheDir, "proot-instrumentation-smoke")
        assertTrue("Could not create PRoot temporary directory: $tempDir",
            tempDir.isDirectory || tempDir.mkdirs())
        val output = File(tempDir, "proot-output.txt")
        output.delete()

        val marker = "PROOT_EXTERNAL_LOADER_SMOKE_OK"
        val disableProotSeccompForTranslation =
            InstrumentationRegistry.getArguments().getString("disable_proot_seccomp") == "1"
        val command = listOf(
            proot.absolutePath,
            "--kill-on-exit",
            "-0",
            "-w", "/system",
            "-r", "/",
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "/system/bin/sh",
            "-c",
            "printf 'PROOT_UID='; id -u; printf 'PROOT_GID='; id -g; printf '%s\\n' $marker",
        )

        val process = ProcessBuilder(command).apply {
            val processEnvironment = environment()
            processEnvironment["PROOT_LOADER"] = loader.absolutePath
            processEnvironment["PROOT_TMP_DIR"] = tempDir.absolutePath
            processEnvironment.remove("PROOT_NO_SECCOMP")
            if (disableProotSeccompForTranslation) {
                // libndk_translation does not currently implement PR_SET_SECCOMP.
                // This disables PRoot's optional seccomp acceleration only for this
                // translated test process; ptrace syscall tracing remains enabled.
                processEnvironment["PROOT_NO_SECCOMP"] = "1"
            }
            redirectErrorStream(true)
            redirectOutput(output)
        }.start()
        println("PROOT_NO_SECCOMP=${if (disableProotSeccompForTranslation) "1" else "unset"}")

        // On the x86_64 16KB CI emulator, ARM64 PRoot runs through
        // libndk_translation and can take longer than native-device execution.
        // Keep a bounded timeout, but leave enough room for translated startup.
        val completed = process.waitFor(60, TimeUnit.SECONDS)
        if (!completed) {
            process.destroyForcibly()
            process.waitFor(3, TimeUnit.SECONDS)
        }
        val log = runCatching { output.readText() }.getOrDefault("(no process output)")
        println("PROOT_SMOKE_EXIT=${if (completed) process.exitValue() else "timeout"}")
        println("PROOT_SMOKE_OUTPUT_BEGIN\n$log\nPROOT_SMOKE_OUTPUT_END")

        assertTrue("PRoot guest command timed out after 60s:\n$log", completed)
        assertEquals("PRoot failed to execute the guest shell:\n$log", 0, process.exitValue())
        assertTrue("External PRoot loader did not run the guest command:\n$log", log.contains(marker))
        assertTrue("PRoot -0 must present guest UID 0; actual output:\\n$log", log.contains("PROOT_UID=0"))
        assertTrue("PRoot -0 must present guest GID 0; actual output:\\n$log", log.contains("PROOT_GID=0"))
    }
}
