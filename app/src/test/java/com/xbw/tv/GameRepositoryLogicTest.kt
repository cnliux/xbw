package com.xbw.tv

import com.xbw.tv.data.repo.GameRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 搜索相关度排序与分页 URL 展开的纯逻辑 */
class GameRepositoryLogicTest {

    @Test
    fun `相关度按完全相等 前缀 包含 其它排序`() {
        assertEquals(0, GameRepository.relevance("魂斗罗", "魂斗罗"))
        assertEquals(1, GameRepository.relevance("魂斗罗力量", "魂斗罗"))
        assertEquals(2, GameRepository.relevance("超级魂斗罗", "魂斗罗"))
        assertEquals(3, GameRepository.relevance("超级玛丽", "魂斗罗"))
        // 大小写不敏感
        assertEquals(0, GameRepository.relevance("Contra", "contra"))
    }

    @Test
    fun `分页模板替换已有 page 参数`() {
        assertEquals(
            "https://www.yikm.net/nes?page=3&tag=0",
            GameRepository.expand("/nes?page=1&tag=0", 3)
        )
    }

    @Test
    fun `分页模板没有 page 参数时追加`() {
        assertEquals(
            "https://www.yikm.net/nes?tag=0&page=2",
            GameRepository.expand("/nes?tag=0", 2)
        )
        assertEquals(
            "https://www.yikm.net/nes?page=2",
            GameRepository.expand("/nes", 2)
        )
        assertTrue(GameRepository.expand("https://example.com/list?page=9", 4).endsWith("page=4"))
    }
}
