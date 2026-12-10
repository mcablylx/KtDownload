package top.mcly99.dl.theme

/**
 * 「局域网传输」页问号弹窗的文案（自研，双语）。
 *
 * 存在理由：设备发现完全依赖 UDP 广播，而**出站广播默认放行、入站广播默认被防火墙拦截**，
 * 于是最常见的故障是单向可见 —— 对方能看到我、我看不到对方。用户没有任何入口能知道
 * 「要放行 UDP 9876 入站」，只能去翻 README 的端口表。
 *
 * 与 [TransferExtraStrings] 同一条理由不进 [UiStrings]：那个 data class 的构造参数已逼近
 * JVM 方法签名 255 槽上限，再平铺字段会「编译通过、运行时 ClassFormatError」。
 *
 * 端口与超时口径必须与 [top.mcly99.dl.utils.AppConstants] 一致（9876 / 9877 / 8080、
 * 广播 2 秒、30 秒移除），`LanHelpStringsTest` 会锁住这几个数字，避免文案与实现漂移。
 */

/** 一条问答；[commands] 是可以直接复制到管理员 PowerShell 的命令，没有就留空。 */
data class LanHelpItem(
    val question: String,
    val answer: String,
    val commands: List<String> = emptyList(),
)

data class LanHelpStrings(
    val title: String,
    /** 问号图标的无障碍描述 */
    val openHelp: String,
    /** 开头一句话讲清机制，用户才知道后面几条为什么要放行端口 */
    val intro: String,
    /** 命令卡片上方的小标题 */
    val commandHint: String,
    val copyCommand: String,
    val copiedCommand: String,
    val close: String,
    val items: List<LanHelpItem>,
)

fun lanHelpStrings(language: String): LanHelpStrings =
    if (language.equals("en-US", ignoreCase = true)) enUSLanHelp else zhCNLanHelp

private val zhCNLanHelp = LanHelpStrings(
    title = "局域网传输 · 常见问题",
    openHelp = "查看常见问题",
    intro = "设备发现靠 UDP 9876 广播（每 2 秒一次，30 秒收不到就移除），文件传输走 TCP 9877，" +
        "网页上传走 TCP 8080（或你在设置里改的端口）。两边的包都要能送到对方，才互相看得见。",
    commandHint = "在管理员 PowerShell 中执行",
    copyCommand = "复制命令",
    copiedCommand = "已复制",
    close = "知道了",
    items = listOf(
        LanHelpItem(
            question = "对方能看到我，我却看不到对方",
            answer = "最常见的原因是 Windows 防火墙把对方发来的广播丢掉了。本机发出的广播属于出站流量，" +
                "默认放行，所以对方能看到你；对方发来的属于入站流量，没有放行规则就被丢弃。" +
                "放行 UDP 9876 入站即可。",
            commands = listOf(
                "New-NetFirewallRule -DisplayName \"KtDownload-UDP9876\" -Direction Inbound -Protocol UDP -LocalPort 9876 -Action Allow -Profile Private",
            ),
        ),
        LanHelpItem(
            question = "能看到设备，但发送文件失败",
            answer = "设备列表走 UDP 9876，文件传输走 TCP 9877，需要在「接收方」那台电脑上放行 TCP 9877 入站；" +
                "同时确认对方的「设备发现」开关是打开的。",
            commands = listOf(
                "New-NetFirewallRule -DisplayName \"KtDownload-TCP9877\" -Direction Inbound -Protocol TCP -LocalPort 9877 -Action Allow -Profile Private",
            ),
        ),
        LanHelpItem(
            question = "发文件时提示要输入配对码",
            answer = "对方开启了「局域网访问需要令牌与配对码」：让对方在「局域网传输 → 设备发现」页顶部看 6 位接收配对码，" +
                "在这里输入即可。连续输错 5 次会被锁 1 分钟。双方都在可信网络时，也可以让对方在设置里关掉这个开关。",
        ),
        LanHelpItem(
            question = "网页上传打不开，或者提示 403",
            answer = "放行网页上传端口的 TCP 入站；地址必须用界面上复制出来的完整地址，手工拼出来的地址一定 403。" +
                "如果你在设置里关掉了「局域网访问需要令牌与配对码」，就不需要 token，直接访问「IP:端口」即可。",
            commands = listOf(
                "New-NetFirewallRule -DisplayName \"KtDownload-TCP8080\" -Direction Inbound -Protocol TCP -LocalPort 8080 -Action Allow -Profile Private",
            ),
        ),
        LanHelpItem(
            question = "怎么快速确认是不是防火墙",
            answer = "临时关掉专用网络防火墙 10 秒：如果对方设备立刻出现，就是防火墙拦的。" +
                "确认完用第二条命令恢复，不要长期关着。",
            commands = listOf(
                "Set-NetFirewallProfile -Profile Private -Enabled False",
                "Set-NetFirewallProfile -Profile Private -Enabled True",
            ),
        ),
        LanHelpItem(
            question = "同一个 Wi-Fi 却互相看不到",
            answer = "确认两台设备在同一网段（例如都是 192.168.31.x）。访客网络、路由器 AP 隔离、" +
                "不同子网都会阻断 UDP 广播。macOS 还需要在「系统设置 → 隐私与安全性 → 本地网络」里允许本应用。",
        ),
        LanHelpItem(
            question = "提示设备发现或接收服务不可用",
            answer = "UDP 9876 或 TCP 9877 被其它程序占用时，对应功能会自动降级，不影响其它功能。" +
                "关掉占用端口的程序后重启本应用即可。",
        ),
    ),
)

private val enUSLanHelp = LanHelpStrings(
    title = "LAN Transfer · Troubleshooting",
    openHelp = "Show troubleshooting",
    intro = "Discovery relies on UDP 9876 broadcasts (every 2 seconds; a device is dropped after 30 seconds " +
        "without one), file transfer uses TCP 9877, and web upload uses TCP 8080 (or the port you configured). " +
        "Both sides must receive each other's packets to see each other.",
    commandHint = "Run in an elevated PowerShell",
    copyCommand = "Copy command",
    copiedCommand = "Copied",
    close = "Got it",
    items = listOf(
        LanHelpItem(
            question = "They can see me, but I cannot see them",
            answer = "The most common cause is the Windows firewall dropping the other device's broadcast. " +
                "Your own broadcast is outbound traffic and allowed by default, so the other side sees you; " +
                "theirs is inbound traffic and is dropped without an allow rule. Allow inbound UDP 9876.",
            commands = listOf(
                "New-NetFirewallRule -DisplayName \"KtDownload-UDP9876\" -Direction Inbound -Protocol UDP -LocalPort 9876 -Action Allow -Profile Private",
            ),
        ),
        LanHelpItem(
            question = "I can see the device but sending fails",
            answer = "The device list uses UDP 9876 while file transfer uses TCP 9877. Allow inbound TCP 9877 " +
                "on the receiving computer, and make sure device discovery is enabled there.",
            commands = listOf(
                "New-NetFirewallRule -DisplayName \"KtDownload-TCP9877\" -Direction Inbound -Protocol TCP -LocalPort 9877 -Action Allow -Profile Private",
            ),
        ),
        LanHelpItem(
            question = "Sending asks for a pairing code",
            answer = "The other device has \"Require token and pairing code for LAN access\" turned on. Ask them for the " +
                "6-digit receive pairing code shown at the top of their LAN Transfer > Devices tab and type it here. " +
                "Five wrong attempts lock that address for one minute. On a trusted network they can also turn the switch off.",
        ),
        LanHelpItem(
            question = "Web upload does not open, or returns 403",
            answer = "Allow inbound TCP on the web upload port, and use the full address copied from the app. " +
                "A hand-typed address always returns 403. If you turned off \"Require token and pairing code for LAN access\" " +
                "in Settings, no token is needed: just open http://IP:port/.",
            commands = listOf(
                "New-NetFirewallRule -DisplayName \"KtDownload-TCP8080\" -Direction Inbound -Protocol TCP -LocalPort 8080 -Action Allow -Profile Private",
            ),
        ),
        LanHelpItem(
            question = "How do I confirm it is the firewall?",
            answer = "Turn the private-profile firewall off for 10 seconds: if the other device appears immediately, " +
                "the firewall was blocking it. Restore it with the second command afterwards; do not leave it off.",
            commands = listOf(
                "Set-NetFirewallProfile -Profile Private -Enabled False",
                "Set-NetFirewallProfile -Profile Private -Enabled True",
            ),
        ),
        LanHelpItem(
            question = "Same Wi-Fi but neither side sees the other",
            answer = "Make sure both devices are on the same subnet (for example both 192.168.31.x). Guest networks, " +
                "router AP isolation and different subnets all block UDP broadcasts. On macOS, allow this app under " +
                "System Settings > Privacy & Security > Local Network.",
        ),
        LanHelpItem(
            question = "Discovery or the receive service is unavailable",
            answer = "When UDP 9876 or TCP 9877 is taken by another program, that feature degrades gracefully and " +
                "the rest of the app keeps working. Close the program holding the port and restart this app.",
        ),
    ),
)
