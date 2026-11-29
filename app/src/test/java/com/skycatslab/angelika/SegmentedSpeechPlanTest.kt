package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Test

class SegmentedSpeechPlanTest {
    @Test fun russianWordsCountFromOneToHundred() {
        val plan = SegmentedSpeechPlan.fromUserRequest("Кассандра, посчитай от одного до ста", "Кассандра")
        assertNotNull(plan)
        assertEquals(13, plan!!.totalParts())
        assertTrue(plan.instructions().contains("от 1 до 8"))
        assertTrue(plan.advance())
        assertTrue(plan.instructions().contains("от 9 до 16"))
        while (plan.advance()) { /* advance through last part */ }
        assertTrue(plan.instructions().contains("от 97 до 100"))
    }

    @Test fun digitsCount() {
        val plan = SegmentedSpeechPlan.fromUserRequest("Считай от 21 до 40", "Кассандра")!!
        assertEquals(3, plan.totalParts())
        assertTrue(plan.instructions().contains("от 21 до 28"))
    }

    @Test fun regularSmallTalkNotSplit() {
        assertNull(SegmentedSpeechPlan.fromUserRequest("Привет, как дела?", "Кассандра"))
        assertNull(SegmentedSpeechPlan.fromUserRequest("Какая цена телефона сегодня?", "Кассандра"))
        assertNull(SegmentedSpeechPlan.fromUserRequest("Посчитай, сколько будет дважды два", "Кассандра"))
    }

    @Test fun longStoryIsLimited() {
        val plan = SegmentedSpeechPlan.fromUserRequest("Расскажи подробно о промышленной революции", "Кассандра")!!
        assertEquals(5, plan.totalParts())
        assertTrue(plan.instructions().contains("часть 1"))
    }
}
