package top.mcly99.dl.theme

/**
 * 「局域网访问是否需要令牌 / 配对码」开关与配对码输入框的独立文案表。
 *
 * 不往 [UiStrings] 里加字段：它的构造签名已逼近 JVM 方法签名 255 槽上限，
 * 再平铺字段会「编译通过、运行时 ClassFormatError」（与 [ShutdownStrings] 同一条理由）。
 */
data class LanTokenStrings(
    /** 网页上传（8080）的访问令牌开关 */
    val title: String,
    val desc: String,
    /** 关闭网页上传令牌时显示的风险提示：此时局域网内任何设备都能打开上传页写文件 */
    val risk: String,
    /** 局域网传输（9877 设备互发文件）是否需要配对码 */
    val pairingSwitchTitle: String,
    val pairingSwitchDesc: String,
    /** 关闭配对码开关时的风险提示：此时局域网内任何设备都能直接发文件进来 */
    val pairingSwitchRisk: String,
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
    title = "网页上传需要访问令牌",
    desc = "开启后：网页上传必须用界面上复制的带 token 的完整地址打开。关闭后：同一局域网内" +
        "直接访问「IP:端口」即可上传，任何设备都能往你的下载目录写文件。",
    risk = "已关闭：局域网内任何设备都能直接打开上传页、往你的下载目录写文件。请只在可信网络下关闭。",
    pairingSwitchTitle = "局域网传输需要匹配码",
    pairingSwitchDesc = "开启后：别的电脑给你发文件时，必须输入下方显示的 6 位匹配码才能传送。" +
        "关闭后：同网段任何设备无需匹配码即可直接给你发文件。",
    pairingSwitchRisk = "已关闭匹配码：局域网内任何设备都能直接给你发文件并写入下载目录。" +
        "请只在可信网络下关闭。",
    pairingCodeTitle = "接收匹配码",
    pairingCodeDesc = "别人给你发文件时需要输入这 6 位数字（匹配码）。匹配码只在本机显示，别发到公网。",
    pairingCodeCopied = "已复制匹配码",
    pairingCodeOff = "已关闭匹配码：同网段设备无需匹配码即可直接发文件给你。",
    dialogTitle = "输入匹配码",
    dialogDesc = { name -> "请输入「$name」上显示的 6 位接收匹配码。" },
    dialogPlaceholder = "6 位数字",
    dialogConfirm = "发送",
    dialogCancel = "取消",
    deviceNeedsPairing = "需要匹配码",
    errorPairingRequired = "对方要求匹配码，请在发送前输入",
    errorPairingRejected = "匹配码不对，或对方暂时锁定，请核对后重试",
)

private fun en() = LanTokenStrings(
    title = "Require access token for web upload",
    desc = "When on: web upload must be opened with the full token URL copied from the app. When off: any " +
        "device on the same LAN can upload by opening http://IP:port/ and write files into your download folder.",
    risk = "Off: any device on the LAN can open the upload page and write files into your download folder. " +
        "Only turn it off on a trusted network.",
    pairingSwitchTitle = "Require pairing code for LAN transfer",
    pairingSwitchDesc = "When on: other computers must type the 6-digit pairing code shown below to send you " +
        "files. When off: any device on the same LAN can send you files without a code.",
    pairingSwitchRisk = "Pairing code off: any device on the LAN can send files into your download folder. " +
        "Only turn it off on a trusted network.",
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
