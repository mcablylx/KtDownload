package top.mcly99.dl.engine

/**
 * 下载速度档位：三档并发天花板。
 *
 * 移植自 GeZi-downloader `SpeedTier`（AGPL-3.0，来源见 third-party/gezi-downloader）：
 * - 标准 [STANDARD]：单文件最多 [STANDARD_CEILING]（512）条连接，最稳、最不容易触发网盘限流；
 * - 输出 [BOOST]：单文件最多 [BOOST_CEILING]（1024）条连接；
 * - 超载 [OVERLOAD]：单文件最多 [OVERLOAD_CEILING]（3000）条连接（实测拐点；引擎物理上限仍为
 *   [top.mcly99.dl.utils.AppConstants.MAX_THREADS]）。
 *
 * 语义是「天花板」而不是「预设值」：用户设置的线程数超过档位上限时会被夹到上限，
 * UI 里也只展示当前档位允许选到的档位，避免出现「界面上能选、实际不生效」。
 */
object SpeedTier {
    const val STANDARD = 0
    const val BOOST = 1
    const val OVERLOAD = 2
    const val TIER_COUNT = 3

    const val STANDARD_CEILING = 512
    const val BOOST_CEILING = 1024
    const val OVERLOAD_CEILING = 3000

    /** 单文件线程数可选档位（最大到超载档天花板） */
    val PRESETS: List<Int> = listOf(
        1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024, 2048, 3000,
    )

    /** 把任意整数归一到合法档位；越界按最近合法值处理，老配置缺省为 0 = 标准。 */
    fun normalize(tier: Int): Int = tier.coerceIn(STANDARD, OVERLOAD)

    /** 当前档位允许的单文件最大连接数。 */
    fun ceiling(tier: Int): Int = when (normalize(tier)) {
        BOOST -> BOOST_CEILING
        OVERLOAD -> OVERLOAD_CEILING
        else -> STANDARD_CEILING
    }

    /** 把期望线程数夹到档位天花板；<=0 原样返回，交给调用方走默认回落。 */
    fun clamp(threads: Int, tier: Int): Int {
        if (threads <= 0) return threads
        return threads.coerceAtMost(ceiling(tier))
    }

    /**
     * 当前档位下界面上应出现的线程档位。
     *
     * 标准档只留 ≤512，输出档留到 1024，超载档留到 3000；若一个都没有至少保留最小档，
     * 避免下拉菜单变空。
     */
    fun visiblePresets(tier: Int): List<Int> {
        val limit = ceiling(tier)
        val visible = PRESETS.filter { it <= limit }
        return visible.ifEmpty { listOf(PRESETS.first()) }
    }
}
