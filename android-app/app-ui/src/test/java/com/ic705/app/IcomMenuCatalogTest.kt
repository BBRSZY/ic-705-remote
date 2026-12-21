package com.ic705.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IcomMenuCatalogTest {

    private val expectedOrder = listOf("PEAK", "SCAN", "SWR", "RECORD", "MDC", "DUP", "KEY", "VIEW", "SET")

    // ---------- 1. defaultItems 完整性 ----------

    @Test
    fun defaultItems_hasNineItemsWithUniqueIds() {
        val items = IcomMenuCatalog.defaultItems
        assertEquals(9, items.size)
        assertEquals(9, items.map { it.id }.toSet().size)
    }

    @Test
    fun defaultItems_hasUniqueTargets() {
        val items = IcomMenuCatalog.defaultItems
        assertEquals(items.size, items.map { it.target }.toSet().size)
        assertEquals(IcomMenuTarget.entries.toSet(), items.map { it.target }.toSet())
    }

    @Test
    fun defaultItems_allTextFieldAreNonBlank() {
        for (item in IcomMenuCatalog.defaultItems) {
            assertTrue("id blank: $item", item.id.isNotBlank())
            assertTrue("titleZh blank: $item", item.titleZh.isNotBlank())
            assertTrue("codeEn blank: $item", item.codeEn.isNotBlank())
            assertTrue("iconResName blank: $item", item.iconResName.isNotBlank())
        }
    }

    @Test
    fun defaultItems_orderingMatchesIc705MenuSpec() {
        val codes = IcomMenuCatalog.defaultItems.map { it.codeEn }
        assertEquals(expectedOrder, codes)
        // Page 1 ordering
        assertEquals(listOf("PEAK", "SCAN", "SWR", "RECORD", "MDC", "DUP"), codes.take(6))
        // Page 2 ordering
        assertEquals(listOf("KEY", "VIEW", "SET"), codes.drop(6))
    }

    @Test
    fun defaultItems_idsMatchExpected() {
        assertEquals(
            listOf("peak", "scan", "swr", "record", "mdc", "repeater", "key", "view", "set"),
            IcomMenuCatalog.defaultItems.map { it.id }
        )
    }

    // ---------- 2. bodycam 布局 2x3 = 6 ----------

    @Test
    fun bodycam_pageSizeIsSix() {
        assertEquals(6, IcomMenuCatalog.pageSize(2, 3))
    }

    @Test
    fun bodycam_pageCountIsTwo() {
        val size = IcomMenuCatalog.pageSize(2, 3)
        assertEquals(2, IcomMenuCatalog.pageCount(IcomMenuCatalog.defaultItems.size, size))
    }

    @Test
    fun bodycam_page0HasSixItemsAndNoEmptySlots() {
        val page0 = IcomMenuCatalog.buildPage(page = 0, columns = 2, rows = 3)
        assertEquals(0, page0.pageIndex)
        assertEquals(2, page0.totalPages)
        assertEquals(2, page0.columns)
        assertEquals(3, page0.rows)
        assertEquals(6, page0.items.size)
        assertEquals(0, page0.emptySlots)
        assertEquals(
            listOf("peak", "scan", "swr", "record", "mdc", "repeater"),
            page0.items.map { it.id }
        )
    }

    @Test
    fun bodycam_page1HasThreeItemsAndThreeEmptySlots() {
        val page1 = IcomMenuCatalog.buildPage(page = 1, columns = 2, rows = 3)
        assertEquals(1, page1.pageIndex)
        assertEquals(2, page1.totalPages)
        assertEquals(3, page1.items.size)
        assertEquals(3, page1.emptySlots)
        assertEquals(listOf("key", "view", "set"), page1.items.map { it.id })
    }

    // ---------- 3. generic 布局 3x3 = 9 ----------

    @Test
    fun generic_pageSizeIsNine() {
        assertEquals(9, IcomMenuCatalog.pageSize(3, 3))
    }

    @Test
    fun generic_pageCountIsOne() {
        val size = IcomMenuCatalog.pageSize(3, 3)
        assertEquals(1, IcomMenuCatalog.pageCount(IcomMenuCatalog.defaultItems.size, size))
    }

    @Test
    fun generic_page0HoldsAllItemsWithoutEmptySlots() {
        val page0 = IcomMenuCatalog.buildPage(page = 0, columns = 3, rows = 3)
        assertEquals(0, page0.pageIndex)
        assertEquals(1, page0.totalPages)
        assertEquals(3, page0.columns)
        assertEquals(3, page0.rows)
        assertEquals(9, page0.items.size)
        assertEquals(0, page0.emptySlots)
        assertEquals(IcomMenuCatalog.defaultItems, page0.items)
    }

    // ---------- 4. 边界与安全 ----------

    @Test
    fun negativePageIndex_clampsToFirstPage() {
        val page = IcomMenuCatalog.buildPage(page = -5, columns = 2, rows = 3)
        assertEquals(0, page.pageIndex)
        assertEquals(listOf("peak", "scan", "swr", "record", "mdc", "repeater"), page.items.map { it.id })
        assertEquals(0, IcomMenuCatalog.clampPageIndex(-5, 2))
    }

    @Test
    fun outOfRangePageIndex_clampsToLastPage() {
        val page = IcomMenuCatalog.buildPage(page = 99, columns = 2, rows = 3)
        assertEquals(1, page.pageIndex)
        assertEquals(listOf("key", "view", "set"), page.items.map { it.id })
        assertEquals(3, page.emptySlots)
        assertEquals(1, IcomMenuCatalog.clampPageIndex(99, 2))
    }

    @Test
    fun clampPageIndex_handlesIntEdgeValuesAndNonPositiveTotals() {
        assertEquals(0, IcomMenuCatalog.clampPageIndex(Int.MIN_VALUE, 3))
        assertEquals(2, IcomMenuCatalog.clampPageIndex(Int.MAX_VALUE, 3))
        assertEquals(0, IcomMenuCatalog.clampPageIndex(5, 0))
        assertEquals(0, IcomMenuCatalog.clampPageIndex(-5, -3))
    }

    @Test
    fun nonPositiveColumnsOrRows_coerceToAtLeastOne() {
        assertEquals(1, IcomMenuCatalog.pageSize(0, 0))
        assertEquals(3, IcomMenuCatalog.pageSize(-4, 3))
        assertEquals(3, IcomMenuCatalog.pageSize(3, -10))
        assertEquals(1, IcomMenuCatalog.pageSize(Int.MIN_VALUE, Int.MIN_VALUE))

        val page = IcomMenuCatalog.buildPage(page = 0, columns = 0, rows = 0)
        assertEquals(1, page.columns)
        assertEquals(1, page.rows)
        assertEquals(1, page.items.size)
        assertEquals(0, page.pageIndex)
        assertEquals(9, page.totalPages)
        assertEquals(0, page.emptySlots)
        assertEquals("peak", page.items.single().id)
    }

    @Test
    fun nonPositivePageSize_coerceToAtLeastOneWithoutThrowing() {
        assertEquals(9, IcomMenuCatalog.pageCount(9, 0))
        assertEquals(9, IcomMenuCatalog.pageCount(9, -5))
        assertEquals(1, IcomMenuCatalog.pageCount(0, 0))

        assertEquals(IcomMenuCatalog.defaultItems.take(1), IcomMenuCatalog.itemsForPage(0, 0))
        assertEquals(listOf("set"), IcomMenuCatalog.itemsForPage(Int.MAX_VALUE, -3).map { it.id })
        assertEquals(emptyList<IcomMenuItem>(), IcomMenuCatalog.itemsForPage(99, 0, IcomMenuCatalog.defaultItems.take(0)))
    }

    @Test
    fun emptyItems_returnsSingleEmptyPage() {
        val empty = emptyList<IcomMenuItem>()
        assertEquals(1, IcomMenuCatalog.pageCount(0, 6))
        assertEquals(1, IcomMenuCatalog.pageCount(-7, 6))
        assertEquals(emptyList<IcomMenuItem>(), IcomMenuCatalog.itemsForPage(0, 6, empty))
        assertEquals(emptyList<IcomMenuItem>(), IcomMenuCatalog.itemsForPage(5, 6, empty))

        val emptyPage = IcomMenuCatalog.buildPage(page = 3, columns = 2, rows = 3, items = empty)
        assertEquals(0, emptyPage.pageIndex)
        assertEquals(1, emptyPage.totalPages)
        assertEquals(emptyList<IcomMenuItem>(), emptyPage.items)
        assertEquals(6, emptyPage.emptySlots)
        assertEquals(2, emptyPage.columns)
        assertEquals(3, emptyPage.rows)

        val emptyGenericPage = IcomMenuCatalog.buildPage(page = 0, columns = 3, rows = 3, items = empty)
        assertEquals(9, emptyGenericPage.emptySlots)
    }

    @Test
    fun exactMultipleOfPageSize_yieldsNoEmptySlots() {
        val six = IcomMenuCatalog.defaultItems.take(6)
        assertEquals(1, IcomMenuCatalog.pageCount(6, 6))
        val page = IcomMenuCatalog.buildPage(page = 0, columns = 2, rows = 3, items = six)
        assertEquals(1, page.totalPages)
        assertEquals(6, page.items.size)
        assertEquals(0, page.emptySlots)

        assertEquals(2, IcomMenuCatalog.pageCount(7, 6))
        assertEquals(2, IcomMenuCatalog.pageCount(12, 6))
        assertEquals(3, IcomMenuCatalog.pageCount(13, 6))
        assertEquals(6, IcomMenuCatalog.itemsForPage(0, 6, six).size)
    }

    @Test
    fun requiresWifiHint_onlyOnPeakAndMdc() {
        val flagged = IcomMenuCatalog.defaultItems.filter { it.requiresWifiHint }.map { it.target }.toSet()
        assertEquals(setOf(IcomMenuTarget.PEAK_SENTINEL, IcomMenuTarget.SUBPAGE_TX_TAIL), flagged)
        assertEquals(2, IcomMenuCatalog.defaultItems.count { it.requiresWifiHint })

        val peak = IcomMenuCatalog.defaultItems.first { it.id == "peak" }
        assertTrue(peak.requiresWifiHint)
        val mdc = IcomMenuCatalog.defaultItems.first { it.id == "mdc" }
        assertTrue(mdc.requiresWifiHint)
        for (item in IcomMenuCatalog.defaultItems) {
            if (item.id != "peak" && item.id != "mdc") {
                assertFalse("unexpected wifi hint: $item", item.requiresWifiHint)
            }
        }
    }

    @Test
    fun itemDefaultRequiresWifiHintIsFalse() {
        val item = IcomMenuItem("x", "测试", "TEST", "ic_icom_menu_test", IcomMenuTarget.FAVORITE_SCAN)
        assertFalse(item.requiresWifiHint)
    }
}
