package com.agentphonebooth.call

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.telephony.TelephonyManager
import com.agentphonebooth.util.Log
import androidx.core.content.ContextCompat

/**
 * Detects and tracks phone call state changes.
 * Reports state changes to the WebSocket backend.
 */
class CallStateHandler(private val context: Context) {

    companion object {
        private const val TAG = "CallStateHandler"
        private const val RINGING_NUMBER_WAIT_MS = 350L
    }

    interface CallStateListener {
        fun onIncomingCall(number: String, name: String)
        fun onOutgoingCall(number: String)
        fun onCallActive()
        fun onCallEnded()
    }

    private val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
    private var listener: CallStateListener? = null
    private var registered = false
    private val handler = Handler(Looper.getMainLooper())
    private val stateDeduplicator = PhoneStateDeduplicator()
    private val flushPendingRinging = Runnable {
        stateDeduplicator.flushPendingRinging()?.let(::dispatchCallState)
    }

    private val phoneStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context?, intent: Intent?) {
            if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return

            val state = when (intent.getStringExtra(TelephonyManager.EXTRA_STATE)) {
                TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
                TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
                TelephonyManager.EXTRA_STATE_IDLE -> TelephonyManager.CALL_STATE_IDLE
                else -> return
            }
            val explicitNumber = intent.getStringExtra(
                TelephonyManager.EXTRA_INCOMING_NUMBER
            )?.takeIf { it.isNotBlank() }
            val events = stateDeduplicator.onBroadcast(state, explicitNumber)
            handler.removeCallbacks(flushPendingRinging)
            events.forEach(::dispatchCallState)
            if (state == TelephonyManager.CALL_STATE_RINGING && events.isEmpty()) {
                handler.postDelayed(flushPendingRinging, RINGING_NUMBER_WAIT_MS)
            }
        }
    }

    fun setListener(listener: CallStateListener) {
        this.listener = listener
    }

    fun start() {
        if (registered) return
        ContextCompat.registerReceiver(
            context,
            phoneStateReceiver,
            IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        registered = true
    }

    fun stop() {
        if (!registered) return
        handler.removeCallbacks(flushPendingRinging)
        context.unregisterReceiver(phoneStateReceiver)
        registered = false
    }

    private fun dispatchCallState(event: PhoneStateEvent) {
        handleCallStateChanged(event.state, event.number)
    }

    fun getCallState(): Int {
        return telephonyManager.callState
    }

    fun getCallStateLabel(): String {
        return when (telephonyManager.callState) {
            TelephonyManager.CALL_STATE_IDLE -> "IDLE"
            TelephonyManager.CALL_STATE_RINGING -> "RINGING"
            TelephonyManager.CALL_STATE_OFFHOOK -> "OFFHOOK"
            else -> "UNKNOWN"
        }
    }

    fun lookupContactName(number: String): String {
        if (number.isBlank()) return ""

        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(number)
        )

        val projection = arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME)

        context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME)
                if (nameIndex >= 0) {
                    return cursor.getString(nameIndex) ?: ""
                }
            }
        }

        return ""
    }

    fun lookupContactCandidates(query: String): List<Map<String, String>> {
        val needle = query.trim()
        if (needle.isEmpty()) return emptyList()
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.READ_CONTACTS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "lookup_contact skipped: READ_CONTACTS not granted")
            return emptyList()
        }
        val hits = linkedMapOf<String, Map<String, String>>()
        try {
            val filterUri = Uri.withAppendedPath(
                ContactsContract.Contacts.CONTENT_FILTER_URI,
                Uri.encode(needle),
            )
            context.contentResolver.query(
                filterUri,
                arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { contacts ->
                val idIndex = contacts.getColumnIndex(ContactsContract.Contacts._ID)
                val nameIndex = contacts.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME)
                if (idIndex < 0 || nameIndex < 0) return emptyList()
                while (contacts.moveToNext()) {
                    val contactId = contacts.getLong(idIndex)
                    val displayName = contacts.getString(nameIndex) ?: continue
                    if (!ContactNameMatcher.matches(displayName, needle)) continue
                    addPhonesForContact(contactId, displayName, hits)
                }
            }
            if (hits.isEmpty()) {
                contactIdsMatchingGivenOrNickname(needle).forEach { contactId ->
                    addPhonesForContact(contactId, needle, hits)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "lookup_contact query failed", e)
            return emptyList()
        }
        Log.i(TAG, "lookup_contact query tokens=${needle.length} unique=${hits.size}")
        return hits.values.toList()
    }

    private fun addPhonesForContact(
        contactId: Long,
        displayName: String,
        hits: MutableMap<String, Map<String, String>>,
    ) {
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.TYPE,
                ContactsContract.CommonDataKinds.Phone.LABEL,
            ),
            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID}=?",
            arrayOf(contactId.toString()),
            null,
        )?.use { phones ->
            val numberIndex = phones.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            val typeIndex = phones.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
            val labelIndex = phones.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LABEL)
            if (numberIndex < 0) return
            while (phones.moveToNext()) {
                val raw = phones.getString(numberIndex) ?: continue
                val canon = ContactNameMatcher.canonicalDigits(raw)
                if (canon.length !in 3..15 || canon in hits) continue
                val type = if (typeIndex >= 0) phones.getInt(typeIndex) else 0
                val custom = if (labelIndex >= 0) phones.getString(labelIndex) else null
                val label = ContactsContract.CommonDataKinds.Phone.getTypeLabel(
                    context.resources,
                    type,
                    custom,
                ).toString()
                hits[canon] = mapOf(
                    "number" to canon,
                    "name" to displayName,
                    "type" to label.lowercase(),
                )
            }
        }
    }

    private fun contactIdsMatchingGivenOrNickname(needle: String): Set<Long> {
        val ids = mutableSetOf<Long>()
        val resolver = context.contentResolver
        fun addFrom(uri: android.net.Uri, mime: String, nameColumn: String) {
            resolver.query(
                uri,
                arrayOf(ContactsContract.Data.CONTACT_ID, nameColumn),
                "${ContactsContract.Data.MIMETYPE}=?",
                arrayOf(mime),
                null,
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndex(ContactsContract.Data.CONTACT_ID)
                val nameIndex = cursor.getColumnIndex(nameColumn)
                if (idIndex < 0 || nameIndex < 0) return
                while (cursor.moveToNext()) {
                    val value = cursor.getString(nameIndex) ?: continue
                    if (ContactNameMatcher.matches(value, needle)) {
                        ids.add(cursor.getLong(idIndex))
                    }
                }
            }
        }
        try {
            addFrom(
                ContactsContract.Data.CONTENT_URI,
                ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME,
            )
            addFrom(
                ContactsContract.Data.CONTENT_URI,
                ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Nickname.NAME,
            )
        } catch (e: Exception) {
            Log.w(TAG, "lookup_contact given/nickname failed", e)
        }
        return ids
    }

    fun isKnownContact(number: String): Boolean {
        return lookupContactName(number).isNotBlank()
    }

    /**
     * Called by the InCallService or PhoneStateListener when call state changes.
     */
    fun handleCallStateChanged(state: Int, phoneNumber: String?) {
        val number = phoneNumber ?: ""
        val name = lookupContactName(number)

        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                Log.i(TAG, "Incoming call from $number ($name)")
                listener?.onIncomingCall(number, name)
            }
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                Log.i(TAG, "Call active: $number")
                listener?.onCallActive()
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                Log.i(TAG, "Call ended")
                listener?.onCallEnded()
            }
        }
    }
}

internal data class PhoneStateEvent(val state: Int, val number: String)

/** Coalesces Android's duplicate RINGING broadcasts into one call event. */
internal class PhoneStateDeduplicator {
    private var lastState = TelephonyManager.CALL_STATE_IDLE
    private var lastNumber = ""
    private var pendingRinging = false
    private var ringingReported = false

    fun onBroadcast(state: Int, explicitNumber: String?): List<PhoneStateEvent> {
        if (state == TelephonyManager.CALL_STATE_RINGING) {
            if (lastState != TelephonyManager.CALL_STATE_RINGING) {
                lastState = state
                lastNumber = ""
                pendingRinging = false
                ringingReported = false
            }
            if (!explicitNumber.isNullOrBlank()) lastNumber = explicitNumber
            if (ringingReported) return emptyList()
            if (lastNumber.isBlank()) {
                pendingRinging = true
                return emptyList()
            }
            pendingRinging = false
            ringingReported = true
            return listOf(PhoneStateEvent(state, lastNumber))
        }

        val events = mutableListOf<PhoneStateEvent>()
        flushPendingRinging()?.let(events::add)
        if (state == lastState) return events
        lastState = state
        events += PhoneStateEvent(state, lastNumber)
        if (state == TelephonyManager.CALL_STATE_IDLE) {
            lastNumber = ""
            ringingReported = false
        }
        return events
    }

    fun flushPendingRinging(): PhoneStateEvent? {
        if (!pendingRinging || ringingReported) return null
        pendingRinging = false
        ringingReported = true
        return PhoneStateEvent(TelephonyManager.CALL_STATE_RINGING, lastNumber)
    }
}
