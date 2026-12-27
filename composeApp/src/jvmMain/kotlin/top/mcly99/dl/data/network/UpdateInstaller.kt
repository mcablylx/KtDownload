package top.mcly99.dl.data.network

import top.mcly99.dl.utils.AppConstants
import top.mcly99.dl.utils.AppLogger
import top.mcly99.dl.utils.HostPlatform
import java.awt.Desktop
import java.io.IOException
import java.nio.file.Path
import java.util.Base64

/**
 * 打开下载好的安装包，交给系统安装。应用不做静默安装。
 *
 * - macOS：用 Desktop.open 打开 dmg（Finder 挂载，用户拖入应用程序）；应用不必退出。
 * - Windows：**先退出自身，再启动安装向导**。
 *
 * Windows 的顺序很关键。旧实现是「先启动安装器，睡 800ms 再退出自己」，但
 * `exitApplication()` 并不保证进程真的结束（JCEF / AWT / 托盘任一没放手就会挂住），
 * 于是安装器启动时旧进程还占着 `KtDownload.exe`，文件覆盖失败 —— 表现就是
 * 「点更新没反应 / 安装失败，任务管理器里还挂着一个进程」。
 *
 * 现在改成：起一个**独立于本进程**的等待进程（PowerShell），让它等本进程 PID 消失后
 * 再启动安装器；本进程随后立刻走退出流程。等待进程不随 JVM 退出而结束，
 * 所以即使本进程要靠看门狗强杀，安装器也一定是在进程彻底消失之后才启动。
 *
 * 等待有上限（[AppConstants.UPDATE_INSTALLER_WAIT_TIMEOUT_MS]），超时也会启动安装器 ——
 * 宁可退化成旧行为，也不能让用户点了更新却什么都没发生。
 *
 * 安装器是 `perUserInstall = false` 的**按机器安装**包（装到 Program Files，普通用户
 * 只有读权限），而 jpackage 产出的 exe 清单是 `asInvoker`。所以延迟启动时必须
 * `Start-Process -Verb RunAs` 触发 UAC 提权，并显式 `-WindowStyle Normal`，否则
 * 从隐藏的 PowerShell 拉起的安装器既写不了安装目录，也没有可见向导窗口 ——
 * 表现就是「火绒点了允许，但安装界面没弹出来」。
 */
object UpdateInstaller {

    /**
     * 打开安装包。
     *
     * @param onExit Windows 下在安排好等待进程后调用，用于干净退出应用；macOS 下不调用。
     * @return 是否成功发起安装。
     */
    fun open(file: Path, platform: HostPlatform, onExit: () -> Unit): Boolean = runCatching {
        if (!java.nio.file.Files.isRegularFile(file)) {
            AppLogger.warn("Update", "安装包不存在: $file")
            return false
        }
        when (platform) {
            HostPlatform.MACOS -> {
                if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                    AppLogger.warn("Update", "当前环境不支持 Desktop.open，无法打开 dmg")
                    return false
                }
                Desktop.getDesktop().open(file.toFile())
                AppLogger.info("Update", "已打开 dmg: ${file.fileName}")
            }
            HostPlatform.WINDOWS -> {
                val pid = ProcessHandle.current().pid()
                val installer = file.toAbsolutePath().toString()
                if (launchAfterExit(pid, installer, file.fileName.toString())) {
                    // 等待进程已经就位，本进程可以立刻退出；安装器会在 PID 消失后启动
                    onExit()
                } else {
                    // 退路（L-09）：PowerShell 起不来时，不能直接运行安装器 ——
                    // 按机器安装需要管理员权限，asInvoker 的直接启动写不了 Program Files，
                    // 表现是「应用退出了、什么都没装上」。这里改为让用户在资源管理器里
                    // 右键「以管理员身份运行」，并明确告知是哪个文件。
                    AppLogger.warn("Update", "无法安排延迟启动，请在资源管理器中手动以管理员身份运行安装器: $installer")
                    revealInExplorer(installer)
                    Thread {
                        Thread.sleep(800)
                        onExit()
                    }.apply { isDaemon = true }.start()
                }
            }
            HostPlatform.UNSUPPORTED -> {
                AppLogger.warn("Update", "不支持的平台，无法打开安装包")
                return false
            }
        }
        true
    }.onFailure { e ->
        AppLogger.warn("Update", "打开安装包失败: ${e.message}", e)
    }.getOrDefault(false)

    /**
     * 在资源管理器里定位安装包（选中但不运行），让用户右键「以管理员身份运行」。
     * 这是没有 PowerShell 可用时的提权退路：`explorer /select` 走的是普通用户权限，
     * 本身不触发 UAC，所以不会在这里把安装器以低权限跑起来。
     */
    internal fun revealInExplorer(installerPath: String) {
        runCatching {
            // 路径用引号包住：安装目录里带空格时 explorer /select 才能正确选中
            ProcessBuilder("explorer.exe", "/select,\"$installerPath\"").start()
        }.onFailure { e ->
            AppLogger.warn("Update", "打开资源管理器定位安装包失败: ${e.message}", e)
        }
    }

    /**
     * 起一个独立进程：等 [pid] 消失后再启动安装器。
     *
     * @return 是否成功拉起等待进程。失败时调用方应退回「立即启动安装器」的旧顺序。
     */
    private fun launchAfterExit(pid: Long, installerPath: String, fileName: String): Boolean = try {
        val timeoutSeconds = (AppConstants.UPDATE_INSTALLER_WAIT_TIMEOUT_MS / 1000L).coerceAtLeast(1L)
        val encoded = encodePowerShellCommand(
            buildDeferredInstallerScript(pid, installerPath, timeoutSeconds)
        )
        // -EncodedCommand 走 Base64(UTF-16LE)，彻底绕开命令行引号转义问题 ——
        // 安装路径里带空格、单引号都不会把脚本拆坏。
        // Windows 自带的是 powershell.exe；个别精简系统 / 只装了 PowerShell 7 的机器只有 pwsh，
        // 两者都能跑同一段脚本，按顺序尝试（L-09）。
        var lastError: Exception? = null
        for (shell in listOf("powershell", "pwsh")) {
            try {
                ProcessBuilder(
                    shell,
                    "-NoProfile",
                    "-NonInteractive",
                    "-WindowStyle", "Hidden",
                    "-EncodedCommand", encoded,
                )
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                AppLogger.info("Update", "已安排安装器在本进程退出后启动: $fileName (pid=$pid, via $shell)")
                return true
            } catch (e: IOException) {
                // 这个可执行文件不存在，换下一个；其它异常照旧向外抛
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("没有可用的 PowerShell")
    } catch (e: Exception) {
        AppLogger.warn("Update", "拉起延迟启动进程失败: ${e.message}", e)
        false
    }

    /**
     * 拼出「等本进程退出后再提权启动安装器」的 PowerShell 脚本。
     *
     * - `Wait-Process` 在目标进程已经消失时会报错，用 `-ErrorAction SilentlyContinue`
     *   吞掉 —— 极端情况下本进程在等待进程起来之前就没了，脚本仍然会照常启动安装器。
     * - `-Verb RunAs`：按机器安装必须管理员权限，否则写入 Program Files 失败（1315）。
     * - `-WindowStyle Normal`：父 PowerShell 是隐藏窗口，显式指定正常窗口，保证安装向导可见。
     * - 启动失败（用户取消 UAC / 被安全软件拦截）时写日志并弹 MessageBox，避免用户
     *   只看到应用消失却不知道该手动运行哪个安装包。
     */
    internal fun buildDeferredInstallerScript(pid: Long, installerPath: String, timeoutSeconds: Long): String {
        val escaped = installerPath.replace("'", "''")
        return "New-Item -ItemType Directory -Force -Path (Join-Path \$env:USERPROFILE '.mclydownload\\logs') | Out-Null; " +
            "\$log = Join-Path \$env:USERPROFILE '.mclydownload\\logs\\update-installer.log'; " +
            "function Log(\$m) { try { Add-Content -LiteralPath \$log -Value ((Get-Date -Format 'yyyy-MM-dd HH:mm:ss') + ' ' + \$m) -Encoding UTF8 } catch {} }; " +
            "Log 'wait old process pid=$pid (timeout ${timeoutSeconds}s)'; " +
            "Wait-Process -Id $pid -Timeout $timeoutSeconds -ErrorAction SilentlyContinue; " +
            "Log 'launch installer: $escaped'; " +
            "try { " +
            "\$p = Start-Process -FilePath '$escaped' -Verb RunAs -WindowStyle Normal -PassThru -ErrorAction Stop; " +
            "Log ('installer started pid=' + \$p.Id) " +
            "} catch { " +
            "Log ('launch failed: ' + \$_.Exception.Message); " +
            "try { Add-Type -AssemblyName System.Windows.Forms; " +
            "[System.Windows.Forms.MessageBox]::Show((\"无法启动安装程序（可能取消了管理员权限或被杀毒软件拦截）：`n\" + " +
            "\$_.Exception.Message + \"`n`n请手动右键以管理员身份运行：`n$escaped\"), 'KtDownload 更新') | Out-Null } catch {} " +
            "}"
    }

    /** PowerShell `-EncodedCommand` 要求 Base64(UTF-16LE) */
    internal fun encodePowerShellCommand(script: String): String =
        Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
}
