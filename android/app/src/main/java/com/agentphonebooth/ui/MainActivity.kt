package com.agentphonebooth.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.agentphonebooth.R
import com.agentphonebooth.service.BridgeService
import com.agentphonebooth.security.BridgeDesiredState
import com.agentphonebooth.security.SecureTokenStore

/**
 * Minimal status UI for the agent phonebooth.
 * Shows connection status, call state, and provides start/stop controls.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val PERMISSION_REQUEST = 100
        private val REQUIRED_PERMISSIONS = buildList {
            add(Manifest.permission.READ_PHONE_STATE)
            add(Manifest.permission.READ_CALL_LOG)
            add(Manifest.permission.CALL_PHONE)
            add(Manifest.permission.ANSWER_PHONE_CALLS)
            add(Manifest.permission.RECORD_AUDIO)
            add(Manifest.permission.READ_SMS)
            add(Manifest.permission.SEND_SMS)
            add(Manifest.permission.RECEIVE_SMS)
            add(Manifest.permission.READ_CONTACTS)
            add(Manifest.permission.INTERNET)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
    }

    private var bridgeService: BridgeService? = null
    private var serviceBound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as BridgeService.LocalBinder
            bridgeService = binder.getService()
            serviceBound = true
            updateStatus()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bridgeService = null
            serviceBound = false
        }
    }

    // UI elements
    private lateinit var statusText: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var tokenInput: EditText
    private lateinit var saveTokenButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)
        tokenInput = findViewById(R.id.tokenInput)
        saveTokenButton = findViewById(R.id.saveTokenButton)
        if (SecureTokenStore.load(this).isNotBlank()) {
            tokenInput.hint = "Phone credential saved"
        }

        saveTokenButton.setOnClickListener {
            val token = tokenInput.text.toString().trim()
            if (token.isBlank()) {
                statusText.text = "Enter the device phone credential"
            } else {
                SecureTokenStore.save(this, token)
                tokenInput.text.clear()
                tokenInput.hint = "Phone credential saved"
                statusText.text = "Credential saved — restart the bridge"
            }
        }

        startButton.setOnClickListener {
            if (checkPermissions()) {
                BridgeService.start(this)
                bindService()
            } else {
                requestPermissions()
            }
        }

        stopButton.setOnClickListener {
            BridgeService.stop(this)
            unbindService()
            statusText.text = "Stopped"
        }

        if (checkPermissions()) {
            maybeAutostartBridge()
        } else {
            requestPermissions()
        }
    }

    override fun onResume() {
        super.onResume()
        if (serviceBound) {
            updateStatus()
        }
    }

    override fun onDestroy() {
        if (serviceBound) {
            unbindService(connection)
            serviceBound = false
        }
        super.onDestroy()
    }

    private fun maybeAutostartBridge() {
        if (!BridgeDesiredState.isRunning(this)) {
            statusText.text = "Stopped — press Start to run the bridge"
            return
        }
        if (SecureTokenStore.load(this).isBlank()) {
            statusText.text = "Save the device phone credential, then Start"
            return
        }
        BridgeService.start(this)
        bindService()
    }

    private fun bindService() {
        val intent = Intent(this, BridgeService::class.java)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun unbindService() {
        if (serviceBound) {
            unbindService(connection)
            serviceBound = false
        }
    }

    private fun updateStatus() {
        val service = bridgeService
        if (service != null && serviceBound) {
            statusText.text = service.getStatus()
        } else {
            statusText.text = "Service not running"
        }
    }

    private fun checkPermissions(): Boolean {
        return REQUIRED_PERMISSIONS.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestPermissions() {
        ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, PERMISSION_REQUEST)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST) {
            if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                maybeAutostartBridge()
            } else {
                statusText.text = "Permissions required — agent phonebooth needs phone, SMS, and audio access"
            }
        }
    }
}
