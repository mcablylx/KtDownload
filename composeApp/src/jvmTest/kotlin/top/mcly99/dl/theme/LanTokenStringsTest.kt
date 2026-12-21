package top.mcly99.dl.theme

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * [LanTokenStrings] 的自检。
 *
 * 这张表描述的是一个会**关掉访问控制**的开关，写错不会崩，只会让用户以为
 * 「少复制一段地址」而把上传页和接收端口一起敞开。所以至少守住：两个语种都完整、
 * 英文表不混中文、配对码相关文案都在（弹窗里少一句，用户就不知道该问谁要码）。
 */
class LanTokenStringsTest {

    private val zh = lanTokenStrings("zh-CN")
    private val en = lanTokenStrings("en-US")
    private val cjk = Regex("[\u4e00-\u9fff]")

    private fun valuesOf(table: LanTokenStrings): List<String> = listOf(
        table.title,
        table.desc,
        table.risk,
        table.pairingSwitchTitle,
        table.pairingSwitchDesc,
        table.pairingSwitchRisk,
        table.pairingCodeTitle,
        table.pairingCodeDesc,
        table.pairingCodeCopied,
        table.pairingCodeOff,
        table.dialogTitle,
        table.dialogDesc("MacBook"),
        table.dialogPlaceholder,
        table.dialogConfirm,
        table.dialogCancel,
        table.deviceNeedsPairing,
        table.errorPairingRequired,
        table.errorPairingRejected,
    )

    @Test
    fun both_languages_are_complete() {
        listOf(zh, en).forEach { table ->
            valuesOf(table).forEachIndexed { index, value ->
                assertTrue(value.isNotBlank(), "第 $index 项文案不能为空")
            }
            assertTrue(table.dialogDesc("MacBook").contains("MacBook"), "弹窗描述要带上对方设备名")
        }
    }

    @Test
    fun english_table_has_no_chinese_values() {
        val offenders = valuesOf(en).filter { cjk.containsMatchIn(it) }
        assertTrue(offenders.isEmpty(), "en-US 表仍有中文值: $offenders")
    }

    @Test
    fun chinese_and_english_tables_differ() {
        assertNotEquals(zh.title, en.title)
        assertFalse(cjk.containsMatchIn(en.title))
        assertTrue(cjk.containsMatchIn(zh.title))
    }

    @Test
    fun web_token_switch_only_talks_about_web_upload() {
        // 令牌开关与匹配码开关已经拆开：令牌文案只能说网页上传，不能再把配对码算进来
        assertFalse(zh.desc.contains("配对码"), zh.desc)
        assertFalse(zh.desc.contains("匹配码"), zh.desc)
        assertFalse(en.desc.contains("pairing code", ignoreCase = true), en.desc)
    }

    @Test
    fun pairing_switch_text_covers_lan_transfer() {
        assertTrue(zh.pairingSwitchDesc.contains("匹配码"), zh.pairingSwitchDesc)
        assertTrue(en.pairingSwitchDesc.contains("pairing code"), en.pairingSwitchDesc)
        assertTrue(zh.pairingSwitchRisk.contains("匹配码"), zh.pairingSwitchRisk)
        assertTrue(en.pairingSwitchRisk.contains("pairing code", ignoreCase = true), en.pairingSwitchRisk)
    }
}
