package top.mcly99.dl.data.network

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 在线更新的启动顺序：安装器必须等本进程彻底退出后才启动。
 *
 * 这里只测纯函数（脚本拼装与编码）；真正拉起 PowerShell 的部分依赖 Windows 环境，不在单测覆盖范围。
 */
class UpdateInstallerTest {

    @Test
    fun script_waits_for_current_process_before_starting_installer() {
        val script = UpdateInstaller.buildDeferredInstallerScript(
            pid = 4321L,
            installerPath = """C:\Users\Mcly9\AppData\Local\Temp\KtDownload-1.0.8.exe""",
            timeoutSeconds = 30L,
        )
        // 顺序必须是「先等进程消失，再启动安装器」
        val waitIndex = script.indexOf("Wait-Process -Id 4321")
        val startIndex = script.indexOf("Start-Process")
        assertTrue(waitIndex >= 0, "脚本必须等待本进程 PID 消失: $script")
        assertTrue(startIndex > waitIndex, "启动安装器必须排在等待之后: $script")
        assertTrue(script.contains("-Timeout 30"), "等待必须有上限，不能无限等: $script")
        // 进程已经消失时 Wait-Process 会报错，必须吞掉，否则安装器永远起不来
        assertTrue(script.contains("-ErrorAction SilentlyContinue"), "必须容忍进程已提前退出: $script")
    }

    @Test
    fun installer_path_is_single_quoted_and_escaped() {
        val script = UpdateInstaller.buildDeferredInstallerScript(
            pid = 1L,
            installerPath = """D:\下载 目录\it's\KtDownload-1.0.8.exe""",
            timeoutSeconds = 30L,
        )
        // PowerShell 单引号字符串里，单引号本身要写成两个
        assertTrue(script.contains("""Start-Process -FilePath 'D:\下载 目录\it''s\KtDownload-1.0.8.exe'"""), script)
    }

    @Test
    fun encoded_command_is_base64_of_utf16le() {
        val script = UpdateInstaller.buildDeferredInstallerScript(7L, """C:\a b\c.exe""", 30L)
        val encoded = UpdateInstaller.encodePowerShellCommand(script)
        val decoded = String(Base64.getDecoder().decode(encoded), Charsets.UTF_16LE)
        assertEquals(script, decoded)
        // 中文路径不能被编码成乱码
        val cjk = UpdateInstaller.encodePowerShellCommand("Start-Process -FilePath 'D:\\下载\\a.exe'")
        assertEquals(
            "Start-Process -FilePath 'D:\\下载\\a.exe'",
            String(Base64.getDecoder().decode(cjk), Charsets.UTF_16LE),
        )
    }
}
