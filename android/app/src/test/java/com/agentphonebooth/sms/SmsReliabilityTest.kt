package com.agentphonebooth.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsReliabilityTest {
    @Test
    fun blankCommandIdIsRejectedAndReplayDoesNotSendAgain() {
        val ledger = OutboundSmsLedger()
        assertEquals(OutboundSmsAccept.REJECT, ledger.accept("").action)
        assertEquals(OutboundSmsAccept.SEND, ledger.accept("cid-1").action)
        assertEquals(OutboundSmsAccept.REPLAY_PENDING, ledger.accept("cid-1").action)
        ledger.complete("cid-1", true)
        val replay = ledger.accept("cid-1")
        assertEquals(OutboundSmsAccept.REPLAY_COMPLETED, replay.action)
        assertTrue(replay.completedSuccess)
        ledger.complete("cid-1", true)
        assertEquals(OutboundSmsAccept.SEND, ledger.accept("cid-2").action)
    }

    @Test
    fun completedLedgerIsBounded() {
        val ledger = OutboundSmsLedger(maxCompleted = 2)
        ledger.accept("a")
        ledger.complete("a", true)
        ledger.accept("b")
        ledger.complete("b", false)
        ledger.accept("c")
        ledger.complete("c", true)
        assertEquals(OutboundSmsAccept.SEND, ledger.accept("a").action)
        assertEquals(OutboundSmsAccept.REPLAY_COMPLETED, ledger.accept("c").action)
    }

    @Test
    fun timeoutIsAmbiguousAndLatePlatformResultDoesNotDoubleComplete() {
        val life = SmsSendLifecycle()
        assertTrue(life.start("tok"))
        val timeout = life.timeout("tok")
        assertTrue(timeout.first)
        assertFalse(timeout.confirmed)
        assertEquals(SmsSendOutcome.TIMEOUT, timeout.outcome)
        val late = life.platformResult("tok", ok = true)
        assertFalse(late.first)
        assertFalse(late.confirmed)
        assertEquals(SmsSendOutcome.TIMEOUT, late.outcome)
        val missing = life.timeout("tok")
        assertFalse(missing.first)
    }

    @Test
    fun missingResultOnReleaseCancelsOnceWithoutClaimingCarrierSend() {
        val life = SmsSendLifecycle()
        life.start("open")
        val cancelled = life.releaseAll()
        assertEquals(listOf("open"), cancelled)
        val again = life.platformResult("open", ok = true)
        assertFalse(again.first)
        assertEquals(SmsSendOutcome.CANCELLED, again.outcome)
    }

    @Test
    fun inboundQueueDropsOnlyOnDurableAckAndDedupesInboundId() {
        val first = InboundSmsItem("in-1", "+15551212", "hi", 1L)
        val queued = InboundSmsQueuePolicy.enqueue(emptyList(), first)
        val dup = InboundSmsQueuePolicy.enqueue(queued, first)
        assertEquals(1, dup.size)
        assertTrue(InboundSmsQueuePolicy.retainAfterWsEnqueue(wsAccepted = true))
        val afterEnqueue = InboundSmsQueuePolicy.retainUnacked(dup, wsAccepted = true)
        assertEquals(listOf(first), afterEnqueue)
        val afterAck = InboundSmsQueuePolicy.dropAcked(afterEnqueue, "in-1")
        assertTrue(afterAck.isEmpty())
        assertEquals(listOf(first), InboundSmsQueuePolicy.dropAcked(queued, ""))
    }

    @Test
    fun inboundQueueSurvivesDisconnectAndBoundsGrowth() {
        val items = (1..3).map { InboundSmsItem("in-$it", "+1555", "b$it", it.toLong()) }
        var queue = emptyList<InboundSmsItem>()
        items.forEach { queue = InboundSmsQueuePolicy.enqueue(queue, it, maxSize = 2) }
        assertEquals(listOf("in-1", "in-2"), queue.map { it.inboundId })
        val afterDisconnect = InboundSmsQueuePolicy.retainUnacked(queue, wsAccepted = false)
        assertEquals(2, afterDisconnect.size)
    }
}
