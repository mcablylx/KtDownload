package top.mcly99.dl.theme

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [LanHelpStrings] 的自检。
 *
 * 这张表是「问号弹窗」的全部内容：写错了不会崩，只会让用户在最常见的连不上场景里
 * 照着做错事。所以至少守住三件事 —— 两个语种都完整、端口口径与实现一致、
 * 英文表里没有混进中文。
 */
class LanHelpStringsTest {

    private val zh = lanHelpStrings("zh-CN")
    private val en = lanHelpStrings("en-US")
    private val cjk = Regex("[\u4e00-\u9fff]")

    @Test
    fun both_languages_are_complete() {
        listOf(zh, en).forEach { table ->
            assertTrue(table.title.isNotBlank())
            assertTrue(table.openHelp.isNotBlank())
            assertTrue(table.intro.isNotBlank())
            assertTrue(table.commandHint.isNotBlank())
            assertTrue(table.copyCommand.isNotBlank())
            assertTrue(table.copiedCommand.isNotBlank())
            assertTrue(table.close.isNotBlank())
            assertTrue(table.items.isNotEmpty(), "至少要有一条问答")
            table.items.forEach { item ->
                assertTrue(item.question.isNotBlank(), "问题不能为空")
                assertTrue(item.answer.isNotBlank(), "答案不能为空")
            }
        }
    }

    @Test
    fun both_languages_answer_the_same_number_of_questions() {
        // 防止补条目时只改了一张表，另一张表少一条
        assertEquals(zh.items.size, en.items.size)
    }

    @Test
    fun intro_names_the_three_ports_the_engine_actually_uses() {
        // 端口口径必须与 AppConstants 一致：9876 发现 / 9877 传输 / 8080 网页上传
        listOf(zh, en).forEach { table ->
            assertTrue(table.intro.contains("9876"), table.intro)
            assertTrue(table.intro.contains("9877"), table.intro)
            assertTrue(table.intro.contains("8080"), table.intro)
        }
    }

    @Test
    fun one_way_visibility_is_explained_with_a_copyable_udp_rule() {
        // 最常见故障就是「对方能看到我、我看不到对方」，答案必须给出放行入站 UDP 9876 的命令
        listOf(zh, en).forEach { table ->
            val commands = table.items.flatMap { it.commands }
            val udpRule = commands.firstOrNull { it.contains("New-NetFirewallRule") && it.contains("UDP") && it.contains("9876") }
            assertNotNull(udpRule, "缺少放行入站 UDP 9876 的命令")
            assertTrue(udpRule.contains("-Direction Inbound"), udpRule)
        }
    }

    @Test
    fun english_table_has_no_chinese_values() {
        val values = buildList {
            add(en.title)
            add(en.openHelp)
            add(en.intro)
            add(en.commandHint)
            add(en.copyCommand)
            add(en.copiedCommand)
            add(en.close)
            en.items.forEach { item ->
                add(item.question)
                add(item.answer)
                addAll(item.commands)
            }
        }
        val offenders = values.filter { cjk.containsMatchIn(it) }
        assertTrue(offenders.isEmpty(), "en-US 表仍有中文值: $offenders")
    }

    @Test
    fun chinese_and_english_tables_differ() {
        assertNotEquals(zh.title, en.title)
        assertNotEquals(zh.close, en.close)
        assertFalse(cjk.containsMatchIn(en.title))
    }
}
