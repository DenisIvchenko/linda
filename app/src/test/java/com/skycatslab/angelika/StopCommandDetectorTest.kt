package com.skycatslab.angelika

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StopCommandDetectorTest {
    @Test fun acceptsExplicitCommandsWithAssistantName() {
        listOf(
            "Стоп", "Кассандра, стоп", "Кассандра. Стоп!",
            "Кассандра, пожалуйста, остановись", "Кассандра, стой",
            "Ну, Кассандра, стоп, спасибо", "Кассандра, хватит",
            "Кассандра, не продолжай", "Стой, я хочу спросить"
        ).forEach { assertTrue(it, StopCommandDetector.isStopCommand(it, "Кассандра")) }
    }

    @Test fun renamedAssistantDoesNotAcceptOldName() {
        assertFalse(StopCommandDetector.isStopCommand("Кассандра, стоп", "Линда"))
        assertTrue(StopCommandDetector.isStopCommand("Линда, стоп", "Линда"))
    }

    @Test fun doesNotStopOnMentionsAndOtherRequests() {
        listOf(
            "Расскажи, что означает слово стоп",
            "Кассандра, объясни команду стоп",
            "Расскажи дальше о промышленной революции",
            "Кассандра, сколько людей участвовало?",
            "Как называется дорожный знак Стоп?"
        ).forEach { assertFalse(it, StopCommandDetector.isStopCommand(it, "Кассандра")) }
    }
}
