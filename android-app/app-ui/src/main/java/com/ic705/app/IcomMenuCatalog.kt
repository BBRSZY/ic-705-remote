package com.ic705.app

/**
 * Pure-Kotlin implementation of the IC-705 style paged MENU catalog.
 *
 * This file must stay free of Android framework / `R.drawable.*` references so it can be
 * unit-tested on a plain JVM. Icons are addressed by resource *name* only.
 */
enum class IcomMenuTarget {
    PEAK_SENTINEL,
    FAVORITE_SCAN,
    SWR_SWEEP,
    VOICE_REPLAY,
    SUBPAGE_TX_TAIL,
    SUBPAGE_REPEATER,
    SUBPAGE_PHYSICAL_KEYS,
    SUBPAGE_MAIN_MODULES,
    SETTINGS_ACTIVITY
}

data class IcomMenuItem(
    val id: String,
    val titleZh: String,
    val codeEn: String,
    val iconResName: String,
    val target: IcomMenuTarget,
    val requiresWifiHint: Boolean = false
)

data class IcomMenuPage(
    val pageIndex: Int, // 0-based
    val totalPages: Int,
    val columns: Int,
    val rows: Int,
    val items: List<IcomMenuItem>,
    val emptySlots: Int
)

object IcomMenuCatalog {
    val defaultItems: List<IcomMenuItem> = listOf(
        // Page 1 (bodycam 2×3 = 6 slots)
        IcomMenuItem("peak", "频谱寻峰", "PEAK", "ic_icom_menu_peak", IcomMenuTarget.PEAK_SENTINEL, requiresWifiHint = true),
        IcomMenuItem("scan", "收藏扫频", "SCAN", "ic_icom_menu_scan", IcomMenuTarget.FAVORITE_SCAN),
        IcomMenuItem("swr", "驻波检测", "SWR", "ic_icom_menu_swr", IcomMenuTarget.SWR_SWEEP),
        IcomMenuItem("record", "录音回放", "RECORD", "ic_icom_menu_record", IcomMenuTarget.VOICE_REPLAY),
        IcomMenuItem("mdc", "尾音信令", "MDC", "ic_icom_menu_mdc", IcomMenuTarget.SUBPAGE_TX_TAIL, requiresWifiHint = true),
        IcomMenuItem("repeater", "中继设置", "DUP", "ic_icom_menu_repeater", IcomMenuTarget.SUBPAGE_REPEATER),
        // Page 2 (bodycam 2×3 -> 3 items + 3 reserved empty slots)
        IcomMenuItem("key", "实体按键", "KEY", "ic_icom_menu_key", IcomMenuTarget.SUBPAGE_PHYSICAL_KEYS),
        IcomMenuItem("view", "主屏模块", "VIEW", "ic_icom_menu_view", IcomMenuTarget.SUBPAGE_MAIN_MODULES),
        IcomMenuItem("set", "连接设置", "SET", "ic_icom_menu_set", IcomMenuTarget.SETTINGS_ACTIVITY)
    )

    /** Items that fit on one page for the given grid; degenerate layouts coerce to at least 1. */
    fun pageSize(columns: Int, rows: Int): Int {
        val safeCols = columns.coerceAtLeast(1)
        val safeRows = rows.coerceAtLeast(1)
        return safeCols * safeRows
    }

    /** Number of pages needed for [totalItems]; an empty catalog still has one (empty) page. */
    fun pageCount(totalItems: Int, pageSize: Int): Int {
        if (totalItems <= 0) {
            return 1
        }
        val safePageSize = pageSize.coerceAtLeast(1)
        return (totalItems + safePageSize - 1) / safePageSize
    }

    /** Clamps [page] into `0..totalPages-1`; a non-positive page count is treated as 1. */
    fun clampPageIndex(page: Int, totalPages: Int): Int {
        val maxIndex = totalPages.coerceAtLeast(1) - 1
        return page.coerceIn(0, maxIndex)
    }

    /** Items on the (clamped) page [page] for a flat [items] list laid out [pageSize] per page. */
    fun itemsForPage(
        page: Int,
        pageSize: Int,
        items: List<IcomMenuItem> = defaultItems
    ): List<IcomMenuItem> {
        if (items.isEmpty()) {
            return emptyList()
        }
        val safePageSize = pageSize.coerceAtLeast(1)
        val totalPages = pageCount(items.size, safePageSize)
        val safePage = clampPageIndex(page, totalPages)
        val start = safePage * safePageSize
        val end = (start + safePageSize).coerceAtMost(items.size)
        if (start >= items.size) {
            return emptyList()
        }
        return items.subList(start, end)
    }

    /** Fully resolved page model (clamped page index, sanitised grid, reserved empty slots). */
    fun buildPage(
        page: Int,
        columns: Int,
        rows: Int,
        items: List<IcomMenuItem> = defaultItems
    ): IcomMenuPage {
        val safeCols = columns.coerceAtLeast(1)
        val safeRows = rows.coerceAtLeast(1)
        val safePageSize = pageSize(safeCols, safeRows)
        val totalPages = pageCount(items.size, safePageSize)
        val safePage = clampPageIndex(page, totalPages)
        val pageItems = itemsForPage(safePage, safePageSize, items)
        val emptySlots = (safePageSize - pageItems.size).coerceAtLeast(0)
        return IcomMenuPage(
            pageIndex = safePage,
            totalPages = totalPages,
            columns = safeCols,
            rows = safeRows,
            items = pageItems,
            emptySlots = emptySlots
        )
    }

    /** 多于 1 页时才显示右上角页码角标与底栏页码圆点；单页（如 generic 3×3）自动隐藏。 */
    fun shouldShowPageIndicators(totalPages: Int): Boolean = totalPages > 1

    /**
     * 计算紧凑方正 MENU 网格的每行高度（单位 px）：
     * - 基于单列宽 × [aspectRatio]（默认 1.08，略高于正方形以容纳图标+中英文标签）；
     * - 同时受限于容器可用总高度均分上限，确保小屏或分屏下绝不溢出裁切。
     */
    fun computeCompactRowHeightPx(
        availableWidthPx: Int,
        availableHeightPx: Int,
        columns: Int,
        rows: Int,
        gapPx: Int,
        aspectRatio: Float = 1.08f
    ): Int {
        val safeCols = columns.coerceAtLeast(1)
        val safeRows = rows.coerceAtLeast(1)
        val safeGap = gapPx.coerceAtLeast(0)
        val safeWidth = availableWidthPx.coerceAtLeast(1)
        val tileWidth = ((safeWidth - (safeCols - 1) * safeGap) / safeCols).coerceAtLeast(1)
        val desiredRowHeight = (tileWidth * aspectRatio).toInt().coerceAtLeast(1)
        if (availableHeightPx <= 0) {
            return desiredRowHeight
        }
        val maxRowHeight = ((availableHeightPx - (safeRows - 1) * safeGap) / safeRows).coerceAtLeast(1)
        return desiredRowHeight.coerceAtMost(maxRowHeight)
    }
}
