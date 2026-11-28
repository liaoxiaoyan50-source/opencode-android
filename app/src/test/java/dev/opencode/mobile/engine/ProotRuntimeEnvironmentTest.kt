package dev.opencode.mobile.engine

import kotlin.test.Test
import kotlin.test.assertEquals\nimport kotlin.test.assertNull

class ProotRuntimeEnvironmentTest {
    @Test
    fun `proot loader is resolved from Android nativeLibraryDir not writable cache`() {
        val nativeLibraryDir = "/data/app/dev.opencode.mobile/lib/arm64"
        val prootTmpDir = "/data/user/0/dev.opencode.mobile/cache/proot"

        val environment = prootRuntimeEnvironment(nativeLibraryDir, prootTmpDir)

        assertEquals(
            "$nativeLibraryDir/libproot-loader.so",
            environment["PROOT_LOADER"],
        )
        assertEquals(prootTmpDir, environment["PROOT_TMP_DIR"])
    }
}

    @Test
    fun `QEMU mode forces same-architecture guest ELFs through QEMU`() {
        val environment = prootRuntimeEnvironment(
            "/data/app/dev.opencode.mobile/lib/arm64",
            "/data/user/0/dev.opencode.mobile/cache/proot",
            ExecMode.QEMU,
        )

        assertEquals("1", environment["PROOT_FORCE_FOREIGN_BINARY"])
    }

    @Test
    fun `DIRECT mode does not force guest binaries through QEMU`() {
        val environment = prootRuntimeEnvironment(
            "/data/app/dev.opencode.mobile/lib/arm64",
            "/data/user/0/dev.opencode.mobile/cache/proot",
            ExecMode.DIRECT,
        )

        assertNull(environment["PROOT_FORCE_FOREIGN_BINARY"])
    }
