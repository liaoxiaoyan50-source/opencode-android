package dev.opencode.mobile.engine

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Owns one interactive Ubuntu console process. Closing this object always terminates the shell.
 * Chroot mounts are made in the child mount namespace and are reclaimed when that process exits.
 */
class NativeConsoleSession private constructor(
    private val process: Process,
    scope: CoroutineScope,
) {
    val output = MutableStateFlow("正在连接 Ubuntu 控制台…\n")
    val running = MutableStateFlow(true)

    private val writeLock = Any()
    private val sanitizer = AnsiOutputSanitizer()
    private val readerJob = scope.launch(Dispatchers.IO) {
        try {
            InputStreamReader(process.inputStream, StandardCharsets.UTF_8).use { reader ->
                val buffer = CharArray(2048)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    if (count > 0) appendOutput(sanitizer.accept(String(buffer, 0, count)))
                }
            }
        } catch (error: Exception) {
            if (process.isAlive) appendOutput("\n[读取终端输出失败：${error.message}]\n")
        } finally {
            val exitCode = runCatching { process.waitFor() }.getOrNull()
            running.value = false
            if (exitCode != null && exitCode != 0) {
                appendOutput("\n[控制台进程退出，代码：$exitCode]\n")
            } else {
                appendOutput("\n[控制台已结束]\n")
            }
        }
    }

    fun sendLine(line: String) {
        require(line.length <= MAX_INPUT_CHARS) { "单条命令不能超过 $MAX_INPUT_CHARS 个字符" }
        synchronized(writeLock) {
            check(process.isAlive) { "控制台进程已经退出" }
            process.outputStream.apply {
                write(line.toByteArray(StandardCharsets.UTF_8))
                write('\n'.code)
                flush()
            }
        }
    }

    fun sendControl(byte: Int) {
        require(byte in 0..0xff)
        synchronized(writeLock) {
            if (!process.isAlive) return
            process.outputStream.apply {
                write(byte)
                flush()
            }
        }
    }

    fun close() {
        // Share the write lock with sendLine()/sendControl() so a concurrent write can never
        // hit a stream that close() is tearing down.
        synchronized(writeLock) {
            if (process.isAlive) {
                runCatching {
                    process.outputStream.write(4)
                    process.outputStream.flush()
                }
                if (!runCatching { process.waitFor(500, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                    process.destroy()
                }
                if (!runCatching { process.waitFor(800, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                    process.destroyForcibly()
                }
            }
        }
        readerJob.cancel()
        running.value = false
    }

    private fun appendOutput(chunk: String) {
        if (chunk.isEmpty()) return
        synchronized(output) {
            output.value = (output.value + chunk).takeLast(MAX_OUTPUT_CHARS)
        }
    }

    companion object {
        private const val MAX_INPUT_CHARS = 8_192
        private const val MAX_OUTPUT_CHARS = 64 * 1024

        /**
         * Expose Android shared storage only when the normal Android storage permission policy
         * grants it. Root access alone must not bypass scoped-storage restrictions.
         */
        private fun resolveSharedStorageRoot(context: Context): String? {
            val storageRoot = android.os.Environment.getExternalStorageDirectory()
            val granted = hasSharedStorageAccess(
                apiLevel = android.os.Build.VERSION.SDK_INT,
                hasAllFilesAccess = { android.os.Environment.isExternalStorageManager() },
                canReadExternalStorage = {
                    context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                },
                canWriteExternalStorage = {
                    context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                },
            )
            return storageRoot.takeIf { granted && it.isDirectory && it.canRead() }?.absolutePath
        }

        fun probeChrootCapabilities(timeoutSeconds: Long = 30): ChrootCapabilities {
            val probePath = "/data/local/tmp/opencode-mount-probe-${android.os.Process.myPid()}"
            val probe = NativeConsoleCommand.buildChrootProbeCommand(probePath, appPid = android.os.Process.myPid())
            val process = runCatching {
                ProcessBuilder("su", "-c", probe)
                    .redirectErrorStream(true)
                    .start()
            }.getOrNull() ?: return ChrootCapabilities(
                false, false, false, false,
                diagnostic = "无法启动 su。请确认 Root 管理器已允许 OpenCode，并且 su 命令可用。",
            )

            return try {
                if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    return ChrootCapabilities(
                        false, false, false, false,
                        diagnostic = "Root 检测超时。请检查 Root 管理器是否弹出授权窗口，并确认已允许 OpenCode。",
                    )
                }
                val output = process.inputStream.bufferedReader().use { it.readText() }
                NativeConsoleCommand.parseChrootCapabilities(process.exitValue(), output)
            } catch (error: Exception) {
                process.destroyForcibly()
                ChrootCapabilities(
                    false, false, false, false,
                    diagnostic = "Root 检测失败：${error.message ?: error.javaClass.simpleName}",
                )
            }
        }

        fun start(
            context: Context,
            mode: NativeConsoleMode,
            scope: CoroutineScope,
        ): NativeConsoleSession {
            val appContext = context.applicationContext
            val rootfs = File(appContext.filesDir, "rootfs")
            check(rootfs.isDirectory) {
                "Ubuntu 尚未安装。请先在设置页启动一次本地引擎，完成 rootfs 安装。"
            }
            check(File(rootfs, "bin/bash").exists()) { "Ubuntu rootfs 缺少 /bin/bash" }
            check(File(rootfs, "usr/bin/script").exists()) {
                "Ubuntu rootfs 缺少 /usr/bin/script（util-linux），无法创建交互式伪终端。"
            }

            val externalFiles = requireNotNull(appContext.getExternalFilesDir(null)) {
                "Android 外部私有目录当前不可用"
            }
            val workspace = File(externalFiles, "workspace")
            val authDir = File(appContext.filesDir, "oc-auth")
            check(workspace.isDirectory || workspace.mkdirs()) { "无法创建 workspace 目录" }
            check(authDir.isDirectory || authDir.mkdirs()) { "无法创建 OpenCode 配置目录" }
            val sharedStorageRoot = prepareSharedStorageMountPoint(
                rootfs = rootfs,
                sharedStorageRoot = resolveSharedStorageRoot(appContext),
            )

            val processBuilder = when (mode) {
                NativeConsoleMode.PROOT -> {
                    val nativeDir = appContext.applicationInfo.nativeLibraryDir
                    val tmpDir = File(appContext.cacheDir, "proot")
                    check(tmpDir.isDirectory || tmpDir.mkdirs()) { "无法创建 PRoot 临时目录" }
                    val execMode = ExecCompat.detect(rootfs, nativeDir, appContext.filesDir)
                    ProcessBuilder(
                        NativeConsoleCommand.buildProotCommand(
                            nativeDir = nativeDir,
                            rootfs = rootfs.absolutePath,
                            workspace = workspace.absolutePath,
                            authDir = authDir.absolutePath,
                            execMode = execMode,
                            sharedStorageRoot = sharedStorageRoot,
                        ),
                    ).apply {
                        environment().remove("PROOT_FORCE_FOREIGN_BINARY")
                        environment().putAll(
                            prootRuntimeEnvironment(nativeDir, tmpDir.absolutePath, execMode),
                        )
                    }
                }
                NativeConsoleMode.CHROOT -> {
                    val capabilities = probeChrootCapabilities()
                    check(capabilities.available) {
                        capabilities.statusMessage
                    }
                    ProcessBuilder(
                        NativeConsoleCommand.buildChrootCommand(
                            rootfs = rootfs.absolutePath,
                            workspace = workspace.absolutePath,
                            authDir = authDir.absolutePath,
                            useExistingPrivateMountNamespace = capabilities.usesExistingPrivateMountNamespace,
                            sharedStorageRoot = sharedStorageRoot,
                            appPid = android.os.Process.myPid(),
                        ),
                    )
                }
            }

            val process = processBuilder.redirectErrorStream(true).start()
            return NativeConsoleSession(process, scope)
        }
    }
}
