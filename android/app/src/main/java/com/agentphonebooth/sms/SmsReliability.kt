package com.agentphonebooth.sms

enum class OutboundSmsAccept {
    SEND,
    REPLAY_PENDING,
    REPLAY_COMPLETED,
    REJECT,
}

data class OutboundSmsDecision(
    val action: OutboundSmsAccept,
    val completedSuccess: Boolean = false,
)

class OutboundSmsLedger(private val maxCompleted: Int = 64) {
    private val pending = linkedSetOf<String>()
    private val completed = LinkedHashMap<String, Boolean>()

    fun accept(commandId: String): OutboundSmsDecision {
        if (commandId.isBlank()) return OutboundSmsDecision(OutboundSmsAccept.REJECT)
        completed[commandId]?.let {
            return OutboundSmsDecision(OutboundSmsAccept.REPLAY_COMPLETED, it)
        }
        if (commandId in pending) return OutboundSmsDecision(OutboundSmsAccept.REPLAY_PENDING)
        pending.add(commandId)
        return OutboundSmsDecision(OutboundSmsAccept.SEND)
    }

    fun complete(commandId: String, success: Boolean) {
        if (commandId.isBlank()) return
        pending.remove(commandId)
        completed.remove(commandId)
        completed[commandId] = success
        while (completed.size > maxCompleted) {
            val oldest = completed.keys.first()
            completed.remove(oldest)
        }
    }
}

enum class SmsSendOutcome { SUCCESS, FAILURE, TIMEOUT, CANCELLED }

data class SmsSendResult(
    val confirmed: Boolean,
    val outcome: SmsSendOutcome,
    val first: Boolean,
)

class SmsSendLifecycle {
    private val pending = linkedSetOf<String>()
    private val finished = LinkedHashMap<String, SmsSendOutcome>()

    fun start(token: String): Boolean {
        if (token.isBlank() || token in pending || token in finished) return false
        pending.add(token)
        return true
    }

    fun platformResult(token: String, ok: Boolean): SmsSendResult {
        if (token !in pending) {
            return SmsSendResult(
                confirmed = false,
                outcome = finished[token] ?: SmsSendOutcome.CANCELLED,
                first = false,
            )
        }
        pending.remove(token)
        val outcome = if (ok) SmsSendOutcome.SUCCESS else SmsSendOutcome.FAILURE
        finished[token] = outcome
        return SmsSendResult(confirmed = ok, outcome = outcome, first = true)
    }

    fun timeout(token: String): SmsSendResult {
        if (token !in pending) {
            return SmsSendResult(
                confirmed = false,
                outcome = finished[token] ?: SmsSendOutcome.CANCELLED,
                first = false,
            )
        }
        pending.remove(token)
        finished[token] = SmsSendOutcome.TIMEOUT
        return SmsSendResult(confirmed = false, outcome = SmsSendOutcome.TIMEOUT, first = true)
    }

    fun releaseAll(): List<String> {
        val leftover = pending.toList()
        leftover.forEach { token ->
            pending.remove(token)
            finished[token] = SmsSendOutcome.CANCELLED
        }
        return leftover
    }
}

data class InboundSmsItem(
    val inboundId: String,
    val from: String,
    val body: String,
    val timestamp: Long,
)

object InboundSmsQueuePolicy {
    const val DEFAULT_MAX_SIZE = 64

    fun enqueue(
        existing: List<InboundSmsItem>,
        item: InboundSmsItem,
        maxSize: Int = DEFAULT_MAX_SIZE,
    ): List<InboundSmsItem> {
        if (item.inboundId.isBlank() || item.from.isBlank() || item.body.isBlank()) {
            return existing
        }
        if (existing.any { it.inboundId == item.inboundId }) return existing
        if (existing.size >= maxSize) return existing
        return existing + item
    }

    fun retainAfterWsEnqueue(wsAccepted: Boolean): Boolean {
        // Enqueue on the socket is not a durable backend ACK.
        return true
    }

    fun retainUnacked(existing: List<InboundSmsItem>, wsAccepted: Boolean): List<InboundSmsItem> {
        retainAfterWsEnqueue(wsAccepted)
        return existing
    }

    fun dropAcked(existing: List<InboundSmsItem>, inboundId: String): List<InboundSmsItem> {
        if (inboundId.isBlank()) return existing
        return existing.filterNot { it.inboundId == inboundId }
    }
}
