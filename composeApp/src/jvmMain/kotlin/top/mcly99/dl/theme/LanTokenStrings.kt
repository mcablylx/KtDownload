package top.mcly99.dl.theme

/**
 * 「局域网访问是否需要令牌 / 配对码」开关与配对码输入框的独立文案表。
 *
 * 不往 [UiStrings] 里加字段：它的构造签名已逼近 JVM 方法签名 255 槽上限，
 * 再平铺字段会「编译通过、运行时 ClassFormatError」（与 [ShutdownStrings] 同一条理由）。
 */
data class LanTokenStrings(
    val title: String,
    val desc: String,
    /** 关闭开关时显示的风险提示：此时局域网内任何设备都能上传 / 发文件 */
    val risk: String,
    /** 接收配对码区块标题 */
    val pairingCodeTitle: String,
    val pairingCodeDesc: String,
    /** 复制配对码成功提示 */
    val pairingCodeCopied: String,
    /** 开关关闭时配对码位置显示的说明 */
    val pairingCodeOff: String,
    /** 发送前弹出的配对码输入框 */
    val dialogTitle: String,
    /** 参数：对方设备名 */
    val dialogDesc: (String) -> String,
    val dialogPlaceholder: String,
    val dialogConfirm: String,
    val dialogCancel: String,
    /** 设备行上的小标记：对方接收需要配对码 */
    val deviceNeedsPairing: String,
    /** 没带配对码就发（正常不会发生，兜底提示） */
    val errorPairingRequired: String,
    /** 配对码不对 / 被对端限速锁定 */
    val errorPairingRejected: String,
)

fun lanTokenStrings(language: String): LanTokenStrings =
    if (language.startsWith("en", ignoreCase = true)) en() else zh()

private fun zh() = LanTokenStrings(
    title = "局域网访问需要令牌与配对码",
    desc = "开启后：网页上传必须用界面上复制的带 token 的完整地址打开；别的电脑给你发文件时，" +
        "必须输入下方显示的 6 位配对码。关闭后：同一局域网内直接访问「IP:端口」即可上传，" +
        "任何设备也能直接给你发文件。",
    risk = "已关闭：局域网内任何设备都能直接打开上传页、往你的下载目录写文件，也能直接给你发文件。" +
        "请只在可信网络下关闭。",
    pairingCodeTitle = "接收配对码",
    pairingCodeDesc = "别人给你发文件时需要输入这 6 位数字。配对码只在本机显示，别发到公网。",
    pairingCodeCopied = "已复制配对码",
    pairingCodeOff = "已关闭配对：同网段设备无需配对码即可直接发文件给你。",
    dialogTitle = "输入配对码",
    dialogDesc = { name -> "请输入「$name」上显示的 6 位接收配对码。" },
    dialogPlaceholder = "6 位数字",
    dialogConfirm = "发送",
    dialogCancel = "取消",
    deviceNeedsPairing = "需要配对码",
    errorPairingRequired = "对方要求配对码，请在发送前输入",
    errorPairingRejected = "配对码不对，或对方暂时锁定，请核对后重试",
)

private fun en() = LanTokenStrings(
    title = "Require token and pairing code for LAN access",
    desc = "When on: web upload must be opened with the full token URL copied from the app, and other " +
        "computers must type the 6-digit pairing code shown below to send you files. When off: any device " +
        "on the same LAN can upload by opening http://IP:port/ and can send you files directly.",
    risk = "Off: any device on the LAN can open the upload page, write files into your download folder, " +
        "and send you files. Only turn it off on a trusted network.",
    pairingCodeTitle = "Receive pairing code",
    pairingCodeDesc = "Anyone sending you files must type these 6 digits. It is only shown on this machine; " +
        "do not share it on the public internet.",
    pairingCodeCopied = "Pairing code copied",
    pairingCodeOff = "Pairing is off: devices on the same LAN can send you files without a code.",
    dialogTitle = "Enter pairing code",
    dialogDesc = { name -> "Type the 6-digit receive pairing code shown on \"$name\"." },
    dialogPlaceholder = "6 digits",
    dialogConfirm = "Send",
    dialogCancel = "Cancel",
    deviceNeedsPairing = "Pairing code required",
    errorPairingRequired = "The other device requires a pairing code; enter it before sending",
    errorPairingRejected = "Wrong pairing code, or the other device locked this address temporarily",
)
