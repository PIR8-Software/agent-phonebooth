package com.agentphonebooth.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.agentphonebooth.util.Log
import com.agentphonebooth.BuildConfig
import com.agentphonebooth.R
import com.agentphonebooth.audio.AudioBridge
import com.agentphonebooth.audio.PhoneCallSession
import com.agentphonebooth.audio.PlaybackChunkPolicy
import com.agentphonebooth.audio.PlaybackStopPlan
import com.agentphonebooth.call.AudioFailureRecovery
import com.agentphonebooth.call.CallStateHandler
import com.agentphonebooth.call.CallTerminalState
import com.agentphonebooth.call.DisconnectGraceWatchdog
import com.agentphonebooth.call.ReconnectCallState
import com.agentphonebooth.call.StopTeardownPolicy
import com.agentphonebooth.call.TelephonyCommandPolicy
import com.agentphonebooth.call.TelephonyController
import com.agentphonebooth.models.WsMessage
import com.agentphonebooth.models.CallState
import com.agentphonebooth.sms.InboundSmsItem
import com.agentphonebooth.sms.InboundSmsQueuePolicy
import com.agentphonebooth.sms.SmsReceipt
import com.agentphonebooth.sms.SmsReceiptReceiver
import com.agentphonebooth.sms.CarrierMms
import com.agentphonebooth.sms.SmsHandler
import com.agentphonebooth.security.BridgeDesiredState
import com.agentphonebooth.security.SecureTokenStore
import com.agentphonebooth.ui.MainActivity
import com.agentphonebooth.websocket.WebSocketClient
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground service that bridges BCR/BCP audio and phone events
 * to the Agent Phonebooth backend via WebSocket.
 *
 * This is the core of Agent Phonebooth — it runs constantly,
 * listening for calls and routing audio to/from the backend.
 */
class BridgeService : Service(),
    WebSocketClient.WsEventListener,
    CallStateHandler.CallStateListener,
    AudioBridge.AudioListener,
    SmsHandler.SmsListener {

    companion object {
        private const val TAG = "BridgeService"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "agent_phonebooth_channel"

        // Default backend URL — configurable via SharedPreferences
        private const val PREFS_NAME = "agent_phonebooth"
        private const val PREF_WS_URL = "ws_url"
        private const val PREF_SMS_QUEUE = "pending_sms_queue"
        @Volatile private var runningInstance: BridgeService? = null
        private val smsQueueLock = Any()

        fun start(context: Context, persistIntent: Boolean = true) {
            if (persistIntent) BridgeDesiredState.setRunning(context, true)
            val intent = Intent(context, BridgeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            BridgeDesiredState.setRunning(context, false)
            context.stopService(Intent(context, BridgeService::class.java))
        }

        fun forwardIncomingSms(
            context: Context,
            from: String,
            body: String,
            timestamp: Long,
        ) {
            synchronized(smsQueueLock) {
                val prefs = context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                val queue = try {
                    JSONArray(prefs.getString(PREF_SMS_QUEUE, "[]") ?: "[]")
                } catch (_: Exception) {
                    JSONArray()
                }
                val existing = parseSmsQueue(queue)
                val inboundId = UUID.randomUUID().toString()
                val updated = InboundSmsQueuePolicy.enqueue(
                    existing,
                    InboundSmsItem(inboundId, from, body, timestamp),
                )
                prefs.edit().putString(PREF_SMS_QUEUE, serializeSmsQueue(updated).toString()).commit()
            }
            runningInstance?.mainHandler?.post {
                if (runningInstance?.wsConnected == true) {
                    runningInstance?.drainPersistedSms()
                }
            }
        }

        internal fun parseSmsQueue(queue: JSONArray): List<InboundSmsItem> {
            val items = mutableListOf<InboundSmsItem>()
            for (index in 0 until queue.length()) {
                val item = queue.optJSONObject(index) ?: continue
                val from = item.optString("from")
                val body = item.optString("body")
                if (from.isBlank() || body.isBlank()) continue
                val inboundId = item.optString("inbound_id").ifBlank { UUID.randomUUID().toString() }
                items.add(
                    InboundSmsItem(
                        inboundId = inboundId,
                        from = from,
                        body = body,
                        timestamp = item.optLong("timestamp"),
                    )
                )
            }
            return items
        }

        internal fun serializeSmsQueue(items: List<InboundSmsItem>): JSONArray {
            val queue = JSONArray()
            items.forEach { item ->
                queue.put(JSONObject().apply {
                    put("inbound_id", item.inboundId)
                    put("from", item.from)
                    put("body", item.body)
                    put("timestamp", item.timestamp)
                })
            }
            return queue
        }

        internal fun persistSmsQueue(
            prefs: android.content.SharedPreferences,
            items: List<InboundSmsItem>,
        ) {
            if (items.isEmpty()) {
                prefs.edit().remove(PREF_SMS_QUEUE).commit()
            } else {
                prefs.edit().putString(PREF_SMS_QUEUE, serializeSmsQueue(items).toString()).commit()
            }
        }
    }

    // ── Components ──────────────────────────────────────

    private lateinit var webSocketClient: WebSocketClient
    private lateinit var callStateHandler: CallStateHandler
    private lateinit var audioBridge: AudioBridge
    private lateinit var smsHandler: SmsHandler
    private lateinit var telephonyController: TelephonyController
    private lateinit var wakeLock: PowerManager.WakeLock

    // ── State ───────────────────────────────────────────

    @Volatile private var currentCallState: CallState = CallState.IDLE
    @Volatile private var currentAudioSession: Long = 0
    private val callGenerationCounter = AtomicLong(0)
    @Volatile private var currentCallNumber: String = ""
    @Volatile private var currentCallName: String = ""
    private var wsConnected = false
    private var wsStarted = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val disconnectGraceMs = 8_000L
    private lateinit var disconnectGraceWatchdog: DisconnectGraceWatchdog

    private val dialCommandResults = linkedMapOf<String, Boolean>()
    private val binder = LocalBinder()
    // Bounded structured playback cleanup stays off the WebSocket reader thread.
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    inner class LocalBinder : Binder() {
        fun getService(): BridgeService = this@BridgeService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    // ── Lifecycle ───────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        runningInstance = this
        Log.i(TAG, "Bridge service creating...")

        createNotificationChannel()

        // Initialize components
        // Read configured backend URL from SharedPreferences
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val legacyPrefs = getSharedPreferences("agent_phone", MODE_PRIVATE)
        val legacyWsUrl = legacyPrefs.getString(PREF_WS_URL, null)
        val wsUrl = prefs.getString(PREF_WS_URL, null)
            ?: legacyWsUrl
            ?: BuildConfig.DEFAULT_WS_URL
        if (!prefs.contains(PREF_WS_URL) && !legacyWsUrl.isNullOrBlank()) {
            prefs.edit().putString(PREF_WS_URL, legacyWsUrl).commit()
        }
        val phoneToken = SecureTokenStore.load(this)
        Log.i(TAG, "Connecting to backend: $wsUrl")

        webSocketClient = WebSocketClient(wsUrl, phoneToken, this)
        callStateHandler = CallStateHandler(this)
        telephonyController = TelephonyController(this)
        disconnectGraceWatchdog = DisconnectGraceWatchdog(
            mainHandler,
            disconnectGraceMs,
        ) { session ->
            Log.w(TAG, "WebSocket disconnected during call session $session — ending call to protect minutes")
            telephonyController.endCall()
        }
        audioBridge = AudioBridge(this, webSocketClient)
        smsHandler = SmsHandler(this)

        // Wire up listeners
        callStateHandler.setListener(this)
        callStateHandler.start()
        audioBridge.setListener(this)
        smsHandler.setListener(this)
        smsHandler.setWebSocket(webSocketClient)
        SmsReceiptReceiver.publish = ::emitReceipt
        serviceScope.launch {
            while (isActive) {
                CarrierMms.cleanup(this@BridgeService)
                delay(3_600_000L)
            }
        }

        // Acquire wake lock (keep alive during calls)
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AgentPhonebooth::BridgeLock")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "Bridge service starting")

        // Start as foreground service
        BridgeForeground.start(this, NOTIFICATION_ID, buildNotification("Connecting..."))

        // Connect to backend
        if (!wsStarted) {
            wsStarted = true
            webSocketClient.connect()
        }

        return START_STICKY  // Restart if killed
    }

    override fun onDestroy() {
        Log.i(TAG, "Bridge service destroying")
        val stopAction = StopTeardownPolicy.action(currentAudioSession, currentCallState)
        disconnectGraceWatchdog.onDestroy()
        if (stopAction.endPhysicalCall) {
            val terminalCall = CallTerminalState.payload(stopAction.callSession)
            telephonyController.endCall()
            currentCallState = CallState.IDLE
            currentAudioSession = 0
            currentCallNumber = ""
            currentCallName = ""
            webSocketClient.sendCallState(
                terminalCall.state,
                callSession = terminalCall.callSession,
            )
            audioBridge.endCall()
            if (wakeLock.isHeld) wakeLock.release()
        }
        audioBridge.release()
        SmsReceiptReceiver.publish = null
        smsHandler.release()
        callStateHandler.stop()
        serviceScope.cancel()
        webSocketClient.disconnect()
        runningInstance = null
        wsStarted = false
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    // ── WebSocket Events ────────────────────────────────

    override fun onConnected() {
        mainHandler.post {
            disconnectGraceWatchdog.onReconnected()
            wsConnected = true
            updateNotification("Connected")
            Log.i(TAG, "Connected to backend")
            webSocketClient.sendStatusUpdate(0, 0, true)
            ReconnectCallState.payload(
                currentCallState,
                currentAudioSession,
                currentCallNumber,
                currentCallName,
            )?.let { activeCall ->
                Log.i(TAG, "Resyncing ${activeCall.state} call session ${activeCall.callSession}")
                webSocketClient.sendCallState(
                    activeCall.state,
                    activeCall.number,
                    activeCall.name,
                    activeCall.callSession,
                )
            }
            drainPersistedSms()
            smsHandler.receipts.snapshots().forEach(::emitReceipt)
        }
    }

    override fun onDisconnected() {
        mainHandler.post {
            wsConnected = false
            updateNotification("Disconnected — reconnecting...")
            Log.w(TAG, "Disconnected from backend")
            if (currentCallState != CallState.IDLE) {
                Log.w(TAG, "WebSocket lost during active call — ending in ${disconnectGraceMs}ms if not reconnected")
                disconnectGraceWatchdog.onDisconnected(currentAudioSession, currentCallState)
            }
        }
    }

    override fun onMessage(message: WsMessage) {
        Log.d(TAG, "Received: ${message.type}")

        when (message.type) {
            "answer_call" -> {
                val expectedSession = PhoneCallSession.parse(message.data["call_session"])
                if (!TelephonyCommandPolicy.allow(
                        TelephonyCommandPolicy.Command.ANSWER,
                        expectedSession,
                        currentAudioSession,
                        currentCallState,
                    )
                ) {
                    Log.w(TAG, "Rejected answer_call for stale/missing call session")
                    return
                }
                if (!telephonyController.answerCall()) {
                    onError("Unable to answer call; phone permission or call state is invalid")
                }
            }
            "reject_call" -> {
                val expectedSession = PhoneCallSession.parse(message.data["call_session"])
                if (!TelephonyCommandPolicy.allow(
                        TelephonyCommandPolicy.Command.REJECT,
                        expectedSession,
                        currentAudioSession,
                        currentCallState,
                    )
                ) {
                    Log.w(TAG, "Rejected reject_call for stale/missing call session")
                    return
                }
                if (!telephonyController.rejectCall()) {
                    onError("Unable to reject call; phone permission or call state is invalid")
                }
            }
            "end_call" -> {
                val expectedSession = PhoneCallSession.parse(message.data["call_session"])
                if (!TelephonyCommandPolicy.allow(
                        TelephonyCommandPolicy.Command.END,
                        expectedSession,
                        currentAudioSession,
                        currentCallState,
                    )
                ) {
                    Log.w(TAG, "Rejected end_call for stale/missing call session")
                    return
                }
                if (!telephonyController.endCall()) {
                    onError("Unable to end call; phone permission or call state is invalid")
                }
            }
            "play_audio" -> BridgePlaybackControl.playAudio(
                message,
                currentCallState,
                currentAudioSession,
                audioBridge,
                ::onError,
            )
            "playback_complete" -> BridgePlaybackControl.playbackComplete(
                message,
                currentCallState,
                currentAudioSession,
                audioBridge,
            )
            "stop_audio" -> {
                // The stop decision runs here, in backend message order on the
                // WebSocket reader thread, serialized with play_audio admission
                // — so an in-order stop can never be lost to a later chunk's
                // generation bump. Only bounded cleanup and the receipt run
                // off-thread; WebSocket I/O stays responsive.
                when (val plan = BridgePlaybackControl.stopPlan(
                    message,
                    currentCallState,
                    currentAudioSession,
                    audioBridge,
                )) {
                    null, is PlaybackStopPlan.Rejected -> Unit
                    is PlaybackStopPlan.Accepted ->
                        serviceScope.launch {
                            webSocketClient.sendPlaybackStopped(audioBridge.completeStop(plan))
                        }
                }
            }
            "dial_number" -> {
                val number = message.data["number"] as? String ?: return
                val commandId = message.data["command_id"]?.toString()?.trim().orEmpty()
                if (commandId.isEmpty()) return
                val previous = dialCommandResults[commandId]
                if (previous != null) {
                    emitDialCommandResult(commandId, previous)
                    return
                }
                val accepted = if (currentCallState == CallState.IDLE) {
                    telephonyController.dialNumber(number)
                } else {
                    false
                }
                dialCommandResults[commandId] = accepted
                while (dialCommandResults.size > 64) {
                    dialCommandResults.remove(dialCommandResults.entries.first().key)
                }
                emitDialCommandResult(commandId, accepted)
                if (accepted) onOutgoingCall(number)
            }
            "send_mms" -> {
                val id = message.data["command_id"] as? String ?: return
                if (!id.matches(Regex("[a-f0-9]{32}"))) return
                emitReceipt(CarrierMms.send(this, smsHandler.receipts, message.data)
                    ?: smsHandler.receipts.unsupported(id))
            }
            "send_sms" -> {
                val to = message.data["to"] as? String ?: return
                val body = message.data["body"] as? String ?: return
                val commandId = message.data["command_id"] as? String ?: return
                if (message.data.keys.any { it !in setOf("to", "body", "command_id") }) {
                    emitSmsCommandResult(commandId, false)
                    return
                }
                smsHandler.sendSms(to, body, commandId)?.let(::emitReceipt)
                    ?: emitSmsCommandResult(commandId, false)
            }
            "sms_receipt_ack" -> {
                val id = message.data["command_id"] as? String ?: return
                val revision = (message.data["revision"] as? Number)?.toInt() ?: return
                smsHandler.receipts.ack(id, revision)
            }
            "lookup_contact" -> {
                val query = message.data["name"]?.toString()?.trim().orEmpty()
                val commandId = message.data["command_id"]?.toString()?.trim().orEmpty()
                if (query.isEmpty() || commandId.isEmpty()) return
                val candidates = callStateHandler.lookupContactCandidates(query)
                Log.i(TAG, "lookup_contact unique=${candidates.size}")
                val packed = JSONArray()
                for (candidate in candidates) {
                    packed.put(JSONObject().apply {
                        put("number", candidate["number"] ?: "")
                        put("name", candidate["name"] ?: "")
                        put("type", candidate["type"] ?: "")
                    })
                }
                webSocketClient.send(WsMessage(
                    type = "command_result",
                    data = mapOf(
                        "command_id" to commandId,
                        "command" to "lookup_contact",
                        "success" to candidates.isNotEmpty(),
                        "candidates" to packed.toString(),
                    ),
                ))
            }
            "sms_ack" -> {
                val inboundId = message.data["inbound_id"] as? String ?: return
                synchronized(smsQueueLock) {
                    val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    val queue = try {
                        JSONArray(prefs.getString(PREF_SMS_QUEUE, "[]") ?: "[]")
                    } catch (_: Exception) {
                        JSONArray()
                    }
                    val remaining = InboundSmsQueuePolicy.dropAcked(parseSmsQueue(queue), inboundId)
                    persistSmsQueue(prefs, remaining)
                }
            }
        }
    }

    override fun onError(error: String) {
        Log.e(TAG, "WebSocket error: $error")
        updateNotification("Error: $error")
    }

    // ── Call State Events ───────────────────────────────

    override fun onIncomingCall(number: String, name: String) {
        currentCallNumber = number
        currentCallName = name
        if (currentCallState == CallState.IDLE || currentAudioSession <= 0L) {
            currentAudioSession = callGenerationCounter.incrementAndGet()
        }
        currentCallState = CallState.INCOMING
        updateNotification("Incoming: ${name.ifEmpty { number }}")
        webSocketClient.sendCallState("incoming", number, name, currentAudioSession)
    }

    override fun onOutgoingCall(number: String) {
        currentCallNumber = number
        currentCallName = ""
        if (currentCallState == CallState.IDLE || currentAudioSession <= 0L) {
            currentAudioSession = callGenerationCounter.incrementAndGet()
        }
        currentCallState = CallState.DIALING
        updateNotification("Calling: $number")
        webSocketClient.sendCallState("dialing", number, callSession = currentAudioSession)
    }

    override fun onCallActive() {
        currentCallState = CallState.ACTIVE
        currentAudioSession = audioBridge.beginCall(currentAudioSession)
        updateNotification("Active call")
        webSocketClient.sendCallState("active", callSession = currentAudioSession)

        // Ensure audio capture is running
        if (!wakeLock.isHeld) {
            wakeLock.acquire(60 * 60 * 1000L)
        }
        audioBridge.startCapture()
    }

    override fun onCallEnded() {
        val terminalCall = CallTerminalState.payload(currentAudioSession)
        disconnectGraceWatchdog.onTerminal(terminalCall.callSession)
        currentCallState = CallState.IDLE
        currentAudioSession = 0
        currentCallNumber = ""
        currentCallName = ""
        updateNotification("Connected — idle")
        webSocketClient.sendCallState(
            terminalCall.state,
            callSession = terminalCall.callSession,
        )

        audioBridge.endCall()
        if (wakeLock.isHeld) wakeLock.release()
    }

    // ── Audio Events ────────────────────────────────────

    override fun onAudioReady() {
        Log.i(TAG, "Audio pipeline ready")
    }

    override fun onAudioError(error: String, failedSession: Long) {
        Log.e(TAG, "Audio error: $error")
        updateNotification("Audio error: $error")
        val action = AudioFailureRecovery.action(
            failedSession = failedSession,
            advertisedSession = currentAudioSession,
            advertisedState = currentCallState,
        ) ?: return
        disconnectGraceWatchdog.onTerminal(action.eventSession)
        webSocketClient.send(
            WsMessage(
                type = "audio_failure",
                data = mapOf(
                    "call_session" to action.eventSession,
                    "error" to error,
                ),
            )
        )
        if (action.endPhysicalCall) {
            telephonyController.endCall()
        }
        currentCallState = action.advertisedState
        currentAudioSession = action.advertisedSession
        currentCallNumber = ""
        currentCallName = ""
    }

    // ── SMS Events ──────────────────────────────────────

    override fun onSmsReceived(from: String, body: String, timestamp: Long) {
        Log.i(TAG, "Inbound SMS received from $from (${body.length} chars)")
    }

    private fun emitDialCommandResult(commandId: String, success: Boolean) {
        webSocketClient.send(WsMessage(
            type = "command_result",
            data = mapOf(
                "command_id" to commandId,
                "command" to "dial_number",
                "success" to success,
                "status" to if (success) "accepted" else "rejected",
            ),
        ))
    }

    private fun emitReceipt(receipt: SmsReceipt) {
        webSocketClient.send(WsMessage(type = "command_result", data = receipt.wire()))
    }

    private fun emitSmsCommandResult(commandId: String, success: Boolean) {
        webSocketClient.send(WsMessage(
            type = "command_result",
            data = mapOf(
                "command_id" to commandId,
                "command" to "send_sms",
                "rejected" to true,
                "success" to success,
            ),
        ))
    }

    private fun drainPersistedSms() {
        if (!wsConnected) return
        synchronized(smsQueueLock) {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val queue = try {
                JSONArray(prefs.getString(PREF_SMS_QUEUE, "[]") ?: "[]")
            } catch (_: Exception) {
                JSONArray()
            }
            val items = parseSmsQueue(queue)
            items.forEach { item ->
                smsHandler.notifySmsReceived(item.from, item.body, item.timestamp, item.inboundId)
            }
            val remaining = InboundSmsQueuePolicy.retainUnacked(items, wsAccepted = true)
            persistSmsQueue(prefs, remaining)
        }
    }

    // ── Notification ────────────────────────────────────

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Agent Phonebooth",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Agent Phonebooth connection status"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Agent Phonebooth")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_phone_call)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Agent Phonebooth")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_phone_call)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .build()
        }
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    // ── Public API ──────────────────────────────────────

    fun getStatus(): String {
        return buildString {
            append("WebSocket: ${if (wsConnected) "Connected" else "Disconnected"}\n")
            append("Call: $currentCallState\n")
        }
    }

    fun isRunning(): Boolean = wsConnected
}
