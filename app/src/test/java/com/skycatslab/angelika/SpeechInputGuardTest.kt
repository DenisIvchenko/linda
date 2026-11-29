package com.skycatslab.angelika

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechInputGuardTest {
    private val guard = SpeechInputGuard("Кассандра")
    private fun decision(text: String, speaking: Boolean = true, stop: Boolean = false,
                         length: Long = 1200L) =
        guard.classify(text, length, speaking, stop, 5000L)

    @Test fun assistantHearingItsOwnNumberIsIgnored() {
        guard.noteAssistant("r1", "Восемнадцать.", 4500L)
        assertEquals(SpeechInputGuard.Verdict.ECHO, decision("18"))
        assertEquals(SpeechInputGuard.Verdict.ECHO, decision("Восемнадцать"))
    }

    @Test fun assistantHearingItsOwnSentenceIsIgnored() {
        guard.noteAssistant("r1", "Это простой пример. Сложение здесь очень понятное. Результат восемнадцать.", 4500L)
        assertEquals(SpeechInputGuard.Verdict.ECHO, decision("Сложение здесь очень понятное"))
        assertEquals(SpeechInputGuard.Verdict.ECHO, decision("Результат 18"))
    }

    @Test fun stopOverridesEchoAndWordCountCheck() {
        guard.noteAssistant("r1", "Стоп, дальше не рассказываю.", 4500L)
        assertEquals(SpeechInputGuard.Verdict.ACCEPT, decision("Кассандра, стоп", stop = true))
        assertEquals(SpeechInputGuard.Verdict.ACCEPT, decision("Стоп", stop = true, length = 240L))
    }

    @Test fun aNewQuestionCanInterrupt() {
        guard.noteAssistant("r1", "Промышленная революция началась в Англии.", 4500L)
        assertEquals(SpeechInputGuard.Verdict.ACCEPT, decision("А когда она закончилась?"))
    }

    @Test fun isolatedNoiseTranscriptionDuringOutputIsIgnored() {
        assertEquals(SpeechInputGuard.Verdict.ONE_WORD_DURING_OUTPUT, decision("Привет"))
        assertEquals(SpeechInputGuard.Verdict.EMPTY, decision(""))
        assertEquals(SpeechInputGuard.Verdict.WAKE_ONLY, decision("Кассандра"))
        assertEquals(SpeechInputGuard.Verdict.ACCEPT, decision("Кассандра, сколько будет четыре плюс семь?"))
    }

    @Test fun chatterDuringOutputDoesNotStartReplyLoop() {
        assertEquals(SpeechInputGuard.Verdict.ACK_DURING_OUTPUT,
            decision("Да, правильно сказано"))
        assertEquals(SpeechInputGuard.Verdict.ACK_DURING_OUTPUT,
            decision("Да, всё просто"))
        assertEquals(SpeechInputGuard.Verdict.ACCEPT,
            decision("Ага, а сколько будет девять плюс семь?"))
    }

    @Test fun silenceWindowAndDuration() {
        guard.noteAssistant("r1", "Восемнадцать", 1000L)
        assertEquals(SpeechInputGuard.Verdict.ACCEPT, decision("Восемнадцать", speaking = false))
        assertEquals(SpeechInputGuard.Verdict.TOO_SHORT, decision("Что такое", length = 120L))
    }
}
