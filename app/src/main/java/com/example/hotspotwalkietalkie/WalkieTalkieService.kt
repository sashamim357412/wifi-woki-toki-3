package com.example.hotspotwalkietalkie

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class WalkieTalkieService : Service() {

    companion object {
        const val ACTION_START = "walkie.START"
        const val ACTION_STOP = "walkie.STOP"
        const val ACTION_SET_GROUP = "walkie.SET_GROUP"
        const val ACTION_DELETE_GROUP = "walkie.DELETE_GROUP"
        const val ACTION_RESTART_MESH = "walkie.RESTART_MESH"
        const val ACTION_PTT_DOWN = "walkie.PTT_DOWN"
        const val ACTION_PTT_UP = "walkie.PTT_UP"
        const val ACTION_SEND_TEXT = "walkie.SEND_TEXT"
        const val ACTION_SEND_IMAGE = "walkie.SEND_IMAGE"
        const val ACTION_SCAN_GROUPS = "walkie.SCAN_GROUPS"

        const val EVENT_STATUS = "walkie.EVENT_STATUS"
        const val EVENT_MESSAGE = "walkie.EVENT_MESSAGE"
        const val EVENT_SPEAKER = "walkie.EVENT_SPEAKER"
        const val EVENT_PEERS = "walkie.EVENT_PEERS"
        const val EVENT_GROUPS = "walkie.EVENT_GROUPS"
        const val EVENT_PTT_STATE = "walkie.EVENT_PTT_STATE"
        const val EVENT_GROUP_DELETED = "walkie.EVENT_GROUP_DELETED"

        const val EXTRA_GROUP = "group"
        const val EXTRA_PASSWORD = "password"
        const val EXTRA_CALLSIGN = "callsign"
        const val EXTRA_TEXT = "text"
        const val EXTRA_SENDER = "sender"
        const val EXTRA_COUNT = "count"
        const val EXTRA_MEMBERS = "members"
        const val EXTRA_RECEIVING = "receiving"
        const val EXTRA_TRANSMITTING = "transmitting"
        const val EXTRA_PREVIEW_PATH = "preview_path"
        const val EXTRA_JSON = "json"

        private const val CHANNEL_ID = "walkie_audio_channel"
        private const val NOTIFICATION_ID = 2001

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var isTransmitting: Boolean = false
            private set
    }

    private var engine: WalkieTalkieEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireWakeLock()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        when (intent?.action) {

            ACTION_STOP -> {
                isRunning = false
                isTransmitting = false
                stopEngine()
                releaseWakeLock()
                if (Build.VERSION.SDK_INT >= 24) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                // Microphone foreground services require RECORD_AUDIO to be granted first.
                if (Build.VERSION.SDK_INT >= 23 &&
                    checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    isRunning = false
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                startForegroundCompat(createNotification())
                isRunning = true
                acquireWakeLock()
                startEngine(
                    intent.getStringExtra(EXTRA_GROUP) ?: "Public",
                    intent.getStringExtra(EXTRA_PASSWORD) ?: "",
                    intent.getStringExtra(EXTRA_CALLSIGN) ?: Build.MODEL
                )
            }

            ACTION_SET_GROUP -> {
                val group = intent.getStringExtra(EXTRA_GROUP) ?: "Public"
                val password = intent.getStringExtra(EXTRA_PASSWORD) ?: ""
                engine?.setGroup(group, password)
            }

            ACTION_DELETE_GROUP -> {
                val group = intent.getStringExtra(EXTRA_GROUP) ?: ""
                if (group.isNotBlank() && group != "Public") {
                    engine?.deleteGroup(group)
                    engine?.setGroup("Public", "")
                }
            }

            ACTION_RESTART_MESH -> {
                engine?.restartMesh()
            }

            ACTION_PTT_DOWN -> {
                if (engine != null && !isTransmitting) {
                    isTransmitting = true
                    engine?.startTransmitting()
                    sendEvent(
                        EVENT_PTT_STATE,
                        JSONObject().apply { put(EXTRA_TRANSMITTING, true) }
                    )
                    updateNotification("Transmitting voice...")
                }
            }

            ACTION_PTT_UP -> {
                if (isTransmitting) {
                    isTransmitting = false
                    engine?.stopTransmitting()
                    sendEvent(
                        EVENT_PTT_STATE,
                        JSONObject().apply { put(EXTRA_TRANSMITTING, false) }
                    )
                    updateNotification("Local & Mesh voice active in background")
                }
            }

            ACTION_SEND_TEXT -> {
                val message = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                if (message.isNotBlank()) {
                    engine?.sendTextToPeers(message)
                }
            }

            ACTION_SEND_IMAGE -> {
                val path = intent.getStringExtra(EXTRA_PREVIEW_PATH)
                if (!path.isNullOrBlank()) {
                    val file = File(path)
                    if (file.exists()) {
                        Thread {
                            try {
                                val bytes = file.readBytes()
                                engine?.sendImageToPeers(bytes, path)
                            } catch (e: Exception) {
                                sendEvent(
                                    EVENT_STATUS,
                                    JSONObject().apply {
                                        put(EXTRA_TEXT, "Image read failed: ${e.message}")
                                    }
                                )
                            }
                        }.start()
                    }
                }
            }

            ACTION_SCAN_GROUPS -> {
                sendScannedGroups()
            }
        }

        return START_STICKY
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(contentText: String) {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, createNotification(contentText))
        } catch (_: Exception) {
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "HotspotWalkie::BackgroundWakeLock"
                ).apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun sendScannedGroups() {
        val groups = engine?.getScannedGroups().orEmpty()
        val array = JSONArray()

        groups.forEach { group ->
            array.put(
                JSONObject().apply {
                    put("name", group.name)
                    put("locked", group.isLocked)
                    put("count", group.peerIps.size)
                }
            )
        }

        val broadcastIntent = Intent(EVENT_GROUPS).apply {
            setPackage(packageName)
            putExtra(EXTRA_JSON, array.toString())
        }

        sendBroadcast(broadcastIntent)
    }

    private fun startEngine(
        group: String,
        password: String,
        callsign: String
    ) {
        if (engine == null) {
            engine = WalkieTalkieEngine(
                applicationContext,

                onSpeakerState = { receiving, speaker ->
                    sendEvent(
                        EVENT_SPEAKER,
                        JSONObject().apply {
                            put(EXTRA_RECEIVING, receiving)
                            put(EXTRA_SENDER, speaker ?: "")
                        }
                    )
                },

                onPeersUpdate = { count, memberNames ->
                    val membersArray = JSONArray()
                    memberNames.forEach { membersArray.put(it) }
                    sendEvent(
                        EVENT_PEERS,
                        JSONObject().apply {
                            put(EXTRA_COUNT, count)
                            put(EXTRA_MEMBERS, membersArray)
                        }
                    )
                },

                onNewMessage = { message ->
                    sendEvent(
                        EVENT_MESSAGE,
                        JSONObject().apply {
                            put("sender", message.sender)
                            put("text", message.text ?: "")
                            put("imagePath", message.imagePath ?: "")
                            put("timestamp", message.timestamp)
                        }
                    )
                },

                onGroupsUpdate = {
                    // Group discovery updated in engine
                },

                onGroupDeletedByCreator = { deletedGroup ->
                    engine?.setGroup("Public", "")
                    sendEvent(
                        EVENT_GROUP_DELETED,
                        JSONObject().apply {
                            put(EXTRA_GROUP, deletedGroup)
                        }
                    )
                },

                onStatus = { status ->
                    sendEvent(
                        EVENT_STATUS,
                        JSONObject().apply {
                            put(EXTRA_TEXT, status)
                        }
                    )
                }
            )

            engine?.callsign = callsign
            engine?.start()
        } else {
            engine?.callsign = callsign
        }

        engine?.setGroup(group, password)
    }

    private fun sendEvent(
        action: String,
        data: JSONObject
    ) {
        val intent = Intent(action).apply {
            setPackage(packageName)
            putExtra(EXTRA_JSON, data.toString())
        }

        sendBroadcast(intent)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Walkie Talkie Audio",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps local & mesh voice communication active in background"
                setShowBadge(false)
            }

            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(
        contentText: String = "Local & Mesh voice active in background"
    ): Notification {
        val openApp = Intent(this, MainActivity::class.java)

        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openApp,
            if (Build.VERSION.SDK_INT >= 23) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
        )

        val stopIntent = Intent(this, WalkieTalkieService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            if (Build.VERSION.SDK_INT >= 23) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Hotspot Walkie-Talkie")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPendingIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun stopEngine() {
        engine?.stop()
        engine = null
    }

    override fun onDestroy() {
        isRunning = false
        isTransmitting = false
        stopEngine()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
