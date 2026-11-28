package dev.opencode.mobile.engine

import kotlin.test.Test
import kotlin.test.assertEquals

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
