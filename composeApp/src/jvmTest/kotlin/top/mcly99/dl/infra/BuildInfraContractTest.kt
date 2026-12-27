package top.mcly99.dl.infra

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * P2-24 / 25 / 26 / 29 / 30 / 31 的「构建基础设施」契约测试。
 *
 * 这批改的是 build.gradle.kts、GitHub Actions workflow、打包脚本与文档，没有 JVM 行为
 * 可以直接断言，也不适合在单测里真的跑 gradle / codesign / notarytool。沿用
 * UiFixesContractTest 的范式：读源码做静态契约断言，锁住最容易悄悄回退的点 ——
 * action 又变回浮动 @v4、check_01 又被加回触发分支、冒烟用例又被算进 jvmTest、
 * 打包脚本又丢掉 set -e、bat 又变回 LF 换行。
 */
class BuildInfraContractTest {

    @Test
    fun ci_pins_every_action_to_a_full_commit_sha() {
        val refs = actionRefs(repoFile(".github/workflows/ci.yml").readText())
        assertTrue(refs.size >= 4, "ci.yml 至少应有 4 个 action，实际 ${refs.size}")
        refs.forEach { ref ->
            val sha = ref.substringAfterLast('@')
            assertTrue(
                sha.length == 40 && sha.all { it in '0'..'9' || it in 'a'..'f' },
                "action 未 pin 到 40 位 commit SHA：$ref",
            )
        }
    }

    @Test
    fun ci_runs_three_platforms_without_the_legacy_branch() {
        val lines = repoFile(".github/workflows/ci.yml").readText().lines()
        val matrix = lines.first { it.trimStart().startsWith("os: [") }
        assertTrue(matrix.contains("ubuntu-latest") && matrix.contains("macos-latest") &&
            matrix.contains("windows-latest"), "CI 必须是三平台矩阵：$matrix")
        val branches = lines.filter { it.trimStart().startsWith("branches:") }
        assertTrue(branches.isNotEmpty(), "缺少 push.branches")
        assertTrue(branches.none { it.contains("check_01") }, "遗留的 check_01 又被加回常驻触发分支")
        assertTrue(lines.any { it.contains("--no-daemon") }, "CI 构建应带 --no-daemon")
    }

    @Test
    fun ci_does_not_hide_failures_behind_continue_on_error() {
        val ci = repoFile(".github/workflows/ci.yml").readText()
        assertFalse(
            ci.lines().any { it.trimStart().startsWith("continue-on-error:") },
            "三平台都是门禁，不能用 continue-on-error 掩盖平台失败（见 P1-01）",
        )
    }

    @Test
    fun release_workflow_only_creates_a_draft_and_pins_actions() {
        val text = repoFile(".github/workflows/release.yml").readText()
        val refs = actionRefs(text)
        assertTrue(refs.size >= 5, "release.yml 至少应有 5 个 action，实际 ${refs.size}")
        refs.forEach { ref ->
            val sha = ref.substringAfterLast('@')
            assertTrue(sha.length == 40 && sha.all { it in '0'..'9' || it in 'a'..'f' },
                "action 未 pin 到 40 位 commit SHA：$ref")
        }
        assertTrue(text.contains("draft: true"), "发布流程只能产出 draft，不能自动发布")
        assertTrue(text.contains("needs: package"), "发布 job 必须等三平台打包完成")
    }

    @Test
    fun release_workflow_produces_intel_dmg_and_complete_notes() {
        // P1-03：macos-latest 产出 arm64-only dmg，与用户 Intel Mac 不兼容（v1.0.9 禁止安装）；
        // 且 tag 发版时 checkout 不带 ref、说明只靠 GitHub 自动摘要导致每轮人工补 dmg 与改说明。
        val text = repoFile(".github/workflows/release.yml").readText()
        val lines = text.lines()
        val packageStart = lines.indexOfFirst { it.startsWith("  package:") }
        val publishStart = lines.indexOfFirst { it.startsWith("  publish:") }
        assertTrue(packageStart >= 0 && publishStart > packageStart, "缺少 package / publish job")
        val packageBlock = lines.subList(packageStart, publishStart)
            .filter { !it.trimStart().startsWith("#") }
            .joinToString("\n")
        assertTrue(packageBlock.contains("macos-15-intel"), "macOS 打包必须固定 Intel runner，产出 x86_64 dmg")
        assertFalse(packageBlock.contains("macos-latest"),
            "package job 不应再用 macos-latest（arm64-only）打包")

        val checkoutLines = lines.mapIndexedNotNull { i, line ->
            if (line.trimStart().startsWith("uses: actions/checkout@")) i else null
        }
        assertTrue(checkoutLines.size >= 3, "test/package/publish 都需要 checkout，实际 ${checkoutLines.size}")
        checkoutLines.forEach { i ->
            val block = lines.drop(i + 1).take(3).joinToString("\n")
            assertTrue(block.contains("ref: \${{ inputs.tag || github.ref_name }}"),
                "第 ${i + 1} 行的 checkout 未指定 tag ref，可能拿分支代码打指定 tag 的 Release")
        }

        assertTrue(text.contains("body_path: release-body.md"), "发布说明应来自 RELEASE_NOTES.md 模板")
        assertFalse(text.contains("generate_release_notes:"), "不能再依赖 GitHub 自动摘要（不含中文安装说明）")
        assertTrue(text.contains("Assert Windows and macOS installers exist"),
            "发布前必须校验 .exe 与 .dmg 均按本次版本产出")

        val notes = repoFile("RELEASE_NOTES.md").readText()
        assertTrue(notes.contains("{{VERSION}}") && notes.contains("{{TAG}}"), "模板需保留版本占位符")
        assertTrue(notes.contains("Windows") && notes.contains("macOS（Intel / x86_64）"),
            "模板必须同时包含 Windows 与 macOS 安装说明")
        assertTrue(notes.contains("Rosetta 2"), "模板需说明 Apple Silicon 的运行方式")
    }

    @Test
    fun release_workflow_checks_dmg_architecture_and_skips_pkg() {
        // L-03：只检查「dmg 存在」挡不住架构错误；pkg 只是 jpackage 的顺带产物，不应进 Release。
        val text = repoFile(".github/workflows/release.yml").readText()
        val codeLines = text.lines().filter { !it.trimStart().startsWith("#") }
        val collect = codeLines.joinToString("\n")
        assertFalse(collect.contains("-name '*.pkg'"), "Collect installers 不应收集 .pkg（官方只分发 dmg）")
        assertFalse(collect.contains("-name '*.msi'"), "Collect installers 不应收集 .msi（官方只分发 exe）")
        assertTrue(collect.contains("-name '*.dmg'") && collect.contains("-name '*.exe'"), "仍需收集 dmg 与 exe")

        assertTrue(text.contains("Verify macOS app architecture is x86_64"), "macOS 打包后必须校验 dmg 内主程序架构")
        assertTrue(text.contains("lipo -archs"), "架构校验应读取实际的 Mach-O 架构列表")
        val verifyIndex = text.lines().indexOfFirst { it.contains("Verify macOS app architecture is x86_64") }
        val uploadIndex = text.lines().indexOfFirst { it.contains("name: Upload installers") }
        assertTrue(verifyIndex in 0 until uploadIndex, "架构校验必须发生在上传产物之前")

        // 发版说明模板不能写死某个历史版本的升级提示，否则会出现在之后每个版本的说明里
        val notes = repoFile("RELEASE_NOTES.md").readText()
        assertFalse(Regex("""从\s*\d+\.\d+\.\d+\s*/\s*\d+\.\d+\.\d+\s*升级""").containsMatchIn(notes),
            "RELEASE_NOTES.md 不应写死历史版本的升级提示")
    }

    @Test
    fun integration_workflow_runs_real_smoke_suites_and_fails_when_they_are_skipped() {
        // L-12：CDP / JCEF / VLC / ffmpeg 的真实链路以前完全没有 CI 入口。
        val text = repoFile(".github/workflows/integration.yml").readText()
        assertTrue(text.contains(":composeApp:integrationTest"), "必须调用 integrationTest 任务")
        assertTrue(text.contains("KTDL_RUN_INTEGRATION: \"1\""), "必须显式开启 integrationTest")
        assertTrue(text.contains("workflow_dispatch"), "集成冒烟手动触发，不挂在普通 push 上")
        assertTrue(text.contains("Assert enabled suites actually ran"),
            "被启用的链路若被 Assume 跳过必须让 job 失败，避免把「0 失败」误读为「已覆盖」")
        listOf("KTDL_CDP_SMOKE", "KTDL_VLC_SMOKE", "MCLY_JCEF_SMOKE").forEach { env ->
            assertTrue(text.contains(env), "集成工作流应能控制 $env")
        }
        assertTrue(text.contains("--no-configuration-cache"), "与 ci.yml 一致，必须关闭 configuration cache")
    }

    @Test
    fun release_workflow_never_publishes_linux_installers() {
        // P1-08：项目不提供 Linux 版本。构建脚本保留 TargetFormat.Deb（自编译能力），
        // 但官方 Release 不得收集/上传 .deb/.rpm —— 这条一旦回退，下次打 tag 就会
        // 悄悄把 Linux 包混进发布资产（v1.0.5 上就曾挂过一个 328 MB 的 deb）。
        val text = repoFile(".github/workflows/release.yml").readText()
        assertFalse(
            text.contains("-name '*.deb'") || text.contains("-name '*.rpm'"),
            "Collect installers 不能收集 .deb/.rpm，官方不提供 Linux 安装包",
        )
        assertTrue(
            text.contains("Assert no Linux installers are published"),
            "publish 前必须有 .deb/.rpm 硬门禁，防止将来又被加回收集步骤",
        )
        assertTrue(text.contains("exit 1"), "发现 Linux 安装包时必须让 publish job 失败")
        assertTrue(
            repoFile("README.md").readText().contains("本项目不提供 Linux 安装包"),
            "README 必须继续声明不提供 Linux 版本",
        )
        assertTrue(
            repoFile("composeApp/build.gradle.kts").readText().contains("TargetFormat.Deb"),
            "TargetFormat.Deb 要保留：Linux 仍应能自行编译出安装包",
        )
    }

    @Test
    fun smoke_cases_are_excluded_from_jvmTest_and_opt_in_for_integrationTest() {
        val build = repoFile("composeApp/build.gradle.kts").readText()
        assertTrue(build.contains("val integrationTestPatterns"), "缺少共用清单常量")
        assertTrue(build.contains("excludeTestsMatching(pattern)"), "jvmTest 未排除冒烟用例")
        assertTrue(build.contains("includeTestsMatching(pattern)"), "integrationTest 未收录冒烟用例")
        assertTrue(build.contains("KTDL_RUN_INTEGRATION"), "integrationTest 必须是显式 opt-in")
        assertTrue(build.contains("Not part of check"), "integrationTest 不应挂到 check 门禁")
    }

    @Test
    fun smoke_patterns_cover_all_environment_gated_cases() {
        val build = repoFile("composeApp/build.gradle.kts").readText()
        listOf(
            "*BrowserCaptureSmokeTest",
            "*VlcPlaybackSmokeTest",
            "*JcefHolderTest.starts_the_embedded_browser_on_this_machine",
            "*FfmpegMuxerTest.real_ffmpeg_muxes_ts_segments_to_playable_mp4",
            "*FfmpegMuxerTest.real_ffmpeg_muxes_video_with_separate_audio_track",
        ).forEach { pattern ->
            assertTrue(build.contains("\"$pattern\""), "清单缺少冒烟用例：$pattern")
        }
    }

    @Test
    fun vlc_sha_is_injectable_and_no_unknown_sha_is_hardcoded() {
        val build = repoFile("composeApp/build.gradle.kts").readText()
        assertTrue(build.contains("providers.gradleProperty(\"vlcArchiveSha256\")"),
            "归档必须支持 -PvlcArchiveSha256 覆盖（试新版本 / 上游重新打包）")
        assertTrue(build.contains("val vlcExpectedSha256"), "缺少统一的期望 SHA 变量")
        assertTrue(build.contains("verifyVlcArchive"), "打包前必须有归档校验闸门")
        assertTrue(build.contains("本次未校验"), "无期望 SHA 时必须明确告警，不能静默跳过")
        // 三个平台都必须有真 SHA：留 null 等于该平台每次打包都只告警「本次未校验」，
        // 等于安装包里的 libvlc 从来没被校验过（Windows/Linux 就长期是这种状态）。
        assertTrue(build.contains("val pinnedVlcSha256"), "缺少三平台统一的上游 SHA 常量")
        assertFalse(build.contains("else -> null"), "不允许再有平台落到「无期望 SHA」分支")
        assertEquals(3, Regex("\"[0-9a-f]{64}\"").findAll(build).count(),
            "Windows / macOS / Linux 三个 SHA 都要写全 64 位 hex")
        // 回归防线（v1.0.4 Release 的 ubuntu job 就死在这里）：归档路径不能声明成
        // inputs.file —— Linux 上插件的落盘名与 vlcBundleVersion 无关（硬编 3.0.20-2），
        // 声明成输入会在配置校验阶段直接失败，且 optional() 也拦不住。
        assertFalse(build.contains("inputs.file(archive)"),
            "归档不能声明为任务输入：Linux 上文件名与 vlcBundleVersion 不一致会直接让构建失败")
        assertTrue(build.contains("fun cachedVlcArchive()"),
            "三平台归档落地名必须由 cachedVlcArchive() 统一解析")
    }

    @Test
    fun macos_signing_stays_ad_hoc_by_default_but_is_configurable() {
        val build = repoFile("composeApp/build.gradle.kts").readText()
        assertTrue(build.contains("providers.gradleProperty(\"macosSignIdentity\")"))
        assertTrue(build.contains("getOrElse(\"-\")"), "默认必须仍是 ad-hoc 签名，行为不变")
        assertTrue(build.contains("\"--options\", \"runtime\", \"--timestamp\""),
            "真实 Developer ID 签名需要 hardened runtime + 时间戳")
    }

    @Test
    fun snapshot_force_and_save_share_one_serial_domain() {
        // P1-01：掉电续传的静默损坏来自「force 在 diskDispatcher 内、save 在域外」——
        // 两者之间另一个 worker 可能推进游标，快照就领先于真正落盘的字节。
        // 这类时序无法在 JVM 单测里可靠复现，用源码契约锁住结构性不变量：
        // force、save 必须在同一个 withContext(diskDispatcher) 块里，游标推进必须在写盘 lambda 内。
        val engine = repoFile("composeApp/src/jvmMain/kotlin/top/mcly99/dl/engine/DownloadEngine.kt").readText()
        val start = engine.indexOf("suspend fun persistSnapshot()")
        assertTrue(start >= 0, "缺少 persistSnapshot")
        val body = engine.substring(start, start + 1400)
        val forceAt = body.indexOf("channel.force(false)")
        val saveAt = body.indexOf("store.save(table)")
        assertTrue(forceAt >= 0 && saveAt >= 0, "快照必须既 force 又 save")
        val blockStart = body.indexOf("withContext(diskDispatcher)")
        assertTrue(blockStart in 0..forceAt && blockStart < saveAt,
            "force 与 save 必须同在 withContext(diskDispatcher) 块内")

        val writeMark = "val n = channel.write(buffer, at)"
        val writeAt = engine.indexOf(writeMark)
        assertTrue(writeAt >= 0, "写盘 lambda 未找到")
        val advanceAt = engine.indexOf("if (n > 0) segment.cursor += n", writeAt)
        assertTrue(advanceAt >= 0 && advanceAt - writeAt < 250,
            "游标推进必须在写盘 lambda 内、紧跟 channel.write")
    }

    @Test
    fun package_macos_script_fails_fast_and_uses_absolute_paths() {
        val sh = repoFile("package-macos.sh").readText()
        assertTrue(sh.contains("set -euo pipefail"), "打包失败不能继续打印「打包完成！」")
        assertTrue(sh.contains("REPO_ROOT=") && sh.contains("cd \"${'$'}REPO_ROOT\""),
            "必须用脚本自身位置解析路径，不依赖调用者 cwd")
        assertTrue(sh.contains("REPO_ROOT=\"${'$'}SCRIPT_DIR\""),
            "package-macos.sh 位于仓库根目录，REPO_ROOT 必须等于 SCRIPT_DIR，不能再退一级到家目录")
        assertEquals(
            repoFile("gradle.properties").parentFile.canonicalPath,
            repoFile("package-macos.sh").parentFile.canonicalPath,
            "package-macos.sh 与 gradle.properties 必须同处仓库根目录",
        )
        assertTrue(sh.contains("--no-configuration-cache"))
        assertTrue(sh.contains("-t 0"), "read 必须只在交互终端执行，不能阻塞自动化")
        assertTrue(sh.contains("KTDL_NOTARIZE"), "应提供接公证脚本的入口")
    }

    @Test
    fun notarize_script_checks_platform_and_completes_the_full_flow() {
        val sh = repoFile("scripts/notarize-macos.sh").readText()
        assertTrue(sh.contains("set -euo pipefail"))
        assertTrue(sh.contains("uname -s"), "非 macOS 应明确报错退出")
        listOf("notarytool submit", "stapler staple", "spctl --assess", "productsign", "codesign")
            .forEach { step -> assertTrue(sh.contains(step), "公证流程缺少：$step") }
    }

    @Test
    fun installer_bat_is_crlf_and_does_not_block_automation() {
        val text = repoFile("package-installer.bat").readBytes().toString(Charsets.UTF_8)
        // 换行必须由 .gitattributes 的 `*.bat text eol=crlf` 保证：
        // 只靠 Windows 上的 core.autocrlf=true，Linux/macOS 的 checkout 会拿到 LF 文件
        assertTrue(text.contains("\r\n"), "bat 必须是 CRLF 换行（.gitattributes 的 eol=crlf 负责，不能只靠 autocrlf）")
        assertEquals(0, text.replace("\r\n", "").count { it == '\n' }, "bat 不能有裸 LF 行尾")
        assertTrue(text.contains("if not defined CI pause"), "CI 下的 pause 必须可跳过")
    }

    @Test
    fun readme_no_longer_over_promises_offline_packaging() {
        val readme = repoFile("README.md").readText()
        assertFalse(readme.contains("clone 后直接打包即可，全程不联网、不现场编译"),
            "README 不能再无条件承诺 clone 后全程离线")
        assertTrue(readme.contains("默认 clone 不一定包含这些大文件"))
        assertFalse(readme.contains("主要覆盖 Intel x86_64"), "与 universal 预置二进制的措辞矛盾")
        assertTrue(readme.contains("release.yml"), "目录结构应说明发布流程")
        assertTrue(readme.contains("发版时需与"), "版本号硬编码处应提示与 gradle.properties 同步")
    }

    @Test
    fun source_txt_records_the_only_bundled_sha_and_marks_the_gaps() {
        val src = repoFile("third-party/binaries/SOURCE.txt").readText()
        assertTrue(src.contains("50380e56f81d630e3531426a265abf8b3dee6c0822bb7c9e30b532c7d69a65c0"))
        assertTrue(src.contains("<未提供>"), "Windows/Linux 无内置 SHA 必须显式标注")
        assertTrue(src.contains("sparse-checkout"), "必须说明默认 clone 不含大文件")
        assertTrue(src.contains("-PvlcArchiveSha256"), "必须给出注入 SHA 的方式")
    }

    private fun actionRefs(yaml: String): List<String> =
        yaml.lines().mapNotNull { line ->
            val s = line.trim()
            if (s.startsWith("uses:")) s.removePrefix("uses:").trim().substringBefore("#").trim()
            else null
        }

    /** 测试工作目录通常是 composeApp/，也可能是仓库根；逐个候选找。 */
    private fun repoFile(path: String): File =
        listOf(File(path), File("../$path"), File("../../$path"))
            .firstOrNull { it.isFile }
            ?: error("找不到 $path（工作目录 ${System.getProperty("user.dir")}）")
}
