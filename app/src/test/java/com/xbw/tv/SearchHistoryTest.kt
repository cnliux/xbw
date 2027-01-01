package com.xbw.tv

import com.xbw.tv.data.search.SearchHistory
import org.junit.Assert.assertEquals
import org.junit.Test

class SearchHistoryTest {

    @Test
    fun `新关键词置顶并去重`() {
        assertEquals(
            listOf("魂斗罗", "马里奥", "冒险岛"),
            SearchHistory.merge(listOf("马里奥", "魂斗罗", "冒险岛"), "魂斗罗")
        )
        assertEquals(
            listOf("Contra", "魂斗罗"),
            SearchHistory.merge(listOf("魂斗罗", "contra"), "Contra")
        )
    }

    @Test
    fun `最多保留指定条数`() {
        assertEquals(
            listOf("d", "a", "b"),
            SearchHistory.merge(listOf("a", "b", "c"), "d", max = 3)
        )
        assertEquals(emptyList<String>(), SearchHistory.merge(emptyList(), "  "))
    }
}
