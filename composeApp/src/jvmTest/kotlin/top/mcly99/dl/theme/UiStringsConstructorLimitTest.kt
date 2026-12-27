package top.mcly99.dl.theme

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * `UiStrings` 是一个巨型数据类，构造函数参数已经贴着 JVM 的硬上限：
 * 一个方法的描述符最多 255 个参数，再多会直接抛
 * `ClassFormatError: Too many arguments in method signature` —— 而且是在**第一次使用**时才炸，
 * 表现为上百个互不相关的测试同时 `NoClassDefFoundError`（1.0.12 开发时踩过）。
 *
 * 这条契约把失败提前到一处，并说清楚该怎么办：新文案放进各自领域的小字符串类
 * （如 [TransferExtraStrings]、[DownloadKernelStrings]），不要再往 [UiStrings] 里加字段。
 */
class UiStringsConstructorLimitTest {

    private companion object {
        /** JVM 规范对方法参数数量的上限 */
        const val JVM_MAX_PARAMETERS = 255
        /** 留给以后的小修补；低于这个数就该考虑拆分了 */
        const val WARN_THRESHOLD = 250
    }

    @Test
    fun ui_strings_constructor_stays_below_the_jvm_parameter_limit() {
        val largest = UiStrings::class.java.declaredConstructors.maxOfOrNull { it.parameterCount } ?: 0
        assertTrue(
            largest < JVM_MAX_PARAMETERS,
            "UiStrings 构造函数已有 $largest 个参数，达到或超过 JVM 上限 $JVM_MAX_PARAMETERS 会在类加载时抛 " +
                "ClassFormatError。请把新文案放到领域自己的字符串类里，不要继续给 UiStrings 加字段。",
        )
        // 距离上限很近时给出预警：编译器不会提醒，只有这条测试会
        if (largest >= WARN_THRESHOLD) {
            System.err.println(
                "[UiStringsConstructorLimitTest] 警告：UiStrings 构造函数已有 $largest 个参数，" +
                    "距离 JVM 上限 $JVM_MAX_PARAMETERS 只剩 ${JVM_MAX_PARAMETERS - largest} 个",
            )
        }
    }

    @Test
    fun ui_strings_can_be_instantiated_in_both_languages() {
        // 类能否被加载本身也是契约的一部分：ClassFormatError 发生在 <clinit>，这里直接兜住
        assertTrue(zhCN().language.isNotBlank())
        assertTrue(enUS().language.isNotBlank())
    }
}
