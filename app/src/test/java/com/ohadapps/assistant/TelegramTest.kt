package com.ohadapps.assistant

import org.junit.Assert.*
import org.junit.Test

class TelegramTest {
    @Test fun allowedChatFilterIsHard() {
        assertTrue(isAllowedChat(12345L, 12345L))
        assertFalse(isAllowedChat(12345L, 99999L))
        assertFalse(isAllowedChat(0L, 12345L))
        assertFalse(isAllowedChat(12345L, 0L))
    }
    @Test fun offsetOnlyMovesForward() {
        assertEquals(101L, nextOffset(0L, 100L))
        assertEquals(101L, nextOffset(101L, 50L))
        assertEquals(202L, nextOffset(101L, 201L))
    }
    @Test fun tokenNeverReachesLogs() {
        val token = "123456:ABCdef-xyz_token"
        val err = "failed https://api.telegram.org/bot$token/getUpdates timeout"
        val clean = sanitizeForLog(err, token)
        assertFalse(clean.contains(token))
        assertFalse(clean.contains("ABCdef"))
        // Even without knowing the token, the bot<id>:<secret> shape is masked.
        assertFalse(sanitizeForLog(err, "").contains("ABCdef"))
    }
    @Test fun approvalAnswerIsIdempotent() {
        val gate = ApprovalGateState()
        val id = gate.begin()
        assertTrue(gate.tryAnswer(id))   // first answer closes
        assertFalse(gate.tryAnswer(id))  // second answer ignored
        val id2 = gate.begin()
        assertFalse(gate.tryAnswer(id))  // stale id from previous request
        assertTrue(gate.tryAnswer(id2))
        assertFalse(gate.tryAnswer(0L))
    }
}
