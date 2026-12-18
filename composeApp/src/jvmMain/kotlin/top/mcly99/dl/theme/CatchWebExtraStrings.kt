package top.mcly99.dl.theme

/**
 * 「抓网页」结果行的补充文案（复制下载链接按钮）。
 *
 * 不往 [UiStrings] 里加字段：它的构造签名已达 JVM 方法签名槽位上限，
 * 再加字段会编译通过、运行时抛 ClassFormatError（与 [LanTokenStrings] 同一条理由）。
 */
data class CatchWebExtraStrings(
    /** 每条结果上的「复制下载链接」按钮 */
    val copyLink: String,
    /** 复制成功后的应用内提示 */
    val copied: String,
)

fun catchWebExtraStrings(language: String): CatchWebExtraStrings =
    if (language.startsWith("en", ignoreCase = true)) {
        CatchWebExtraStrings(
            copyLink = "Copy download link",
            copied = "Download link copied",
        )
    } else {
        CatchWebExtraStrings(
            copyLink = "复制下载链接",
            copied = "已复制下载链接",
        )
    }
