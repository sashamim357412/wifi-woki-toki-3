package com.example.hotspotwalkietalkie

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

class MainActivity : Activity() {

    companion object {
        private const val REQUEST_PERMISSIONS = 100
        private const val REQUEST_IMAGE = 101
        private const val REQUEST_EXPORT_BACKUP = 102
        private const val REQUEST_IMPORT_BACKUP = 103

        private const val PREFS = "walkie_preferences"
        private const val HISTORY_KEY = "message_history"
        private const val ARCHIVE_FILE = "walkie_archive.json"

        private const val EXTRA_PREVIEW_PATH = "preview_path"
    }

    private lateinit var tvNetworkInfo: TextView
    private lateinit var tvStatus: TextView
    private lateinit var rvMessages: RecyclerView

    private lateinit var btnScanGroups: Button
    private lateinit var btnCreateGroup: Button
    private lateinit var btnSetCallsign: Button
    private lateinit var btnBgPtt: Button
    private lateinit var btnRestore: Button
    private lateinit var btnDeleteGroup: ImageButton
    private lateinit var btnSendText: Button
    private lateinit var btnSendImage: ImageButton
    private lateinit var btnPtt: Button
    private lateinit var etMessage: EditText

    private lateinit var preferences: SharedPreferences
    private lateinit var adapter: ChatAdapter

    private val messages = mutableListOf<ChatMessage>()

    private var currentGroup = "Public"
    private var currentPassword = ""
    private var callsign = Build.MODEL.replace("|", "_")

    private var isPttPressed = false
    private var receiverRegistered = false

    private val ownedGroups = mutableSetOf<String>()
    private val groupPasswords = mutableMapOf<String, String>()
    private val discoveredGroups = mutableListOf<DiscoveredGroupItem>()
    private val currentMembers = mutableListOf<String>()

    data class DiscoveredGroupItem(
        val name: String,
        val isLocked: Boolean,
        val count: Int
    )

    private val serviceReceiver = object : BroadcastReceiver() {

        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return

            when (intent.action) {

                WalkieTalkieService.EVENT_STATUS -> {
                    val jsonText = intent.getStringExtra(WalkieTalkieService.EXTRA_JSON) ?: return
                    try {
                        val status = JSONObject(jsonText)
                            .optString(WalkieTalkieService.EXTRA_TEXT, "Ready")
                        runOnUiThread { tvStatus.text = status }
                    } catch (_: Exception) {
                    }
                }

                WalkieTalkieService.EVENT_MESSAGE -> {
                    val jsonText = intent.getStringExtra(WalkieTalkieService.EXTRA_JSON) ?: return
                    try {
                        val json = JSONObject(jsonText)
                        val message = ChatMessage(
                            sender = json.optString("sender", "Unknown"),
                            text = json.optString("text").ifBlank { null },
                            imagePath = json.optString("imagePath").ifBlank { null },
                            timestamp = json.optLong("timestamp", System.currentTimeMillis())
                        )
                        runOnUiThread { addMessage(message) }
                    } catch (_: Exception) {
                    }
                }

                WalkieTalkieService.EVENT_PEERS -> {
                    val jsonText = intent.getStringExtra(WalkieTalkieService.EXTRA_JSON) ?: return
                    try {
                        val json = JSONObject(jsonText)
                        val count = json.optInt(WalkieTalkieService.EXTRA_COUNT, 0)
                        val membersArr = json.optJSONArray(WalkieTalkieService.EXTRA_MEMBERS)
                        val parsedMembers = mutableListOf<String>()
                        if (membersArr != null) {
                            for (i in 0 until membersArr.length()) {
                                val name = membersArr.optString(i)
                                if (name.isNotBlank()) parsedMembers.add(name)
                            }
                        }
                        runOnUiThread {
                            currentMembers.clear()
                            currentMembers.addAll(parsedMembers)
                            updateNetworkHeader(count)
                        }
                    } catch (_: Exception) {
                    }
                }

                WalkieTalkieService.EVENT_SPEAKER -> {
                    val jsonText = intent.getStringExtra(WalkieTalkieService.EXTRA_JSON) ?: return
                    try {
                        val json = JSONObject(jsonText)
                        val receiving = json.optBoolean(WalkieTalkieService.EXTRA_RECEIVING, false)
                        val sender = json.optString(WalkieTalkieService.EXTRA_SENDER, "")
                        runOnUiThread {
                            tvStatus.text = if (receiving && sender.isNotBlank()) {
                                "Receiving voice from $sender"
                            } else {
                                "Ready"
                            }
                        }
                    } catch (_: Exception) {
                    }
                }

                WalkieTalkieService.EVENT_PTT_STATE -> {
                    val jsonText = intent.getStringExtra(WalkieTalkieService.EXTRA_JSON) ?: return
                    try {
                        val active = JSONObject(jsonText)
                            .optBoolean(WalkieTalkieService.EXTRA_TRANSMITTING, false)
                        runOnUiThread { updatePttUi(active) }
                    } catch (_: Exception) {
                    }
                }

                WalkieTalkieService.EVENT_GROUP_DELETED -> {
                    val jsonText = intent.getStringExtra(WalkieTalkieService.EXTRA_JSON) ?: return
                    try {
                        val deleted = JSONObject(jsonText)
                            .optString(WalkieTalkieService.EXTRA_GROUP, "")
                        runOnUiThread {
                            if (deleted.isNotBlank() && currentGroup == deleted) {
                                currentGroup = "Public"
                                currentPassword = ""
                                currentMembers.clear()
                                updateGroupDeleteButton()
                                updateNetworkHeader(0)
                                saveSettings()
                                Toast.makeText(
                                    this@MainActivity,
                                    "Group #$deleted was deleted by creator",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    } catch (_: Exception) {
                    }
                }

                WalkieTalkieService.EVENT_GROUPS -> {
                    val jsonText = intent.getStringExtra(WalkieTalkieService.EXTRA_JSON) ?: return
                    try {
                        val array = JSONArray(jsonText)
                        discoveredGroups.clear()
                        for (i in 0 until array.length()) {
                            val item = array.getJSONObject(i)
                            discoveredGroups.add(
                                DiscoveredGroupItem(
                                    name = item.optString("name"),
                                    isLocked = item.optBoolean("locked"),
                                    count = item.optInt("count", 0)
                                )
                            )
                        }
                        runOnUiThread { showScannedGroups() }
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        preferences = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        initializeViews()
        loadSettings()
        setupRecyclerView()
        setupButtons()
        registerServiceReceiver()
        loadHistory()
        updateGroupDeleteButton()

        // Android 14+ blocks microphone foreground services until RECORD_AUDIO is granted.
        // Ask first, then start the foreground service from the visible Activity.
        checkPermissions()
        if (hasAudioPermission()) {
            startWalkieService()
        }
    }

    override fun onResume() {
        super.onResume()
        updateBgPttButtonLabel()
        updateGroupDeleteButton()
        updatePttUi(WalkieTalkieService.isTransmitting)
    }

    private fun initializeViews() {
        tvNetworkInfo = findViewById(R.id.tvNetworkInfo)
        tvStatus = findViewById(R.id.tvStatus)
        rvMessages = findViewById(R.id.rvMessages)

        btnScanGroups = findViewById(R.id.btnScanGroups)
        btnCreateGroup = findViewById(R.id.btnCreateGroup)
        btnSetCallsign = findViewById(R.id.btnSetCallsign)
        btnBgPtt = findViewById(R.id.btnBgPtt)
        btnRestore = findViewById(R.id.btnRestore)
        btnDeleteGroup = findViewById(R.id.btnDeleteGroup)

        btnSendText = findViewById(R.id.btnSendText)
        btnSendImage = findViewById(R.id.btnSendImage)
        btnPtt = findViewById(R.id.btnPtt)

        etMessage = findViewById(R.id.etMessage)
    }

    private fun loadSettings() {
        currentGroup = preferences.getString("current_group", "Public") ?: "Public"
        currentPassword = preferences.getString("current_password", "") ?: ""
        callsign = preferences.getString("callsign", Build.MODEL.replace("|", "_")) ?: Build.MODEL

        ownedGroups.addAll(preferences.getStringSet("owned_groups", emptySet()) ?: emptySet())

        val savedPasswords = preferences.getString("group_passwords", "{}") ?: "{}"
        try {
            val json = JSONObject(savedPasswords)
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                groupPasswords[key] = json.optString(key)
            }
        } catch (_: Exception) {
        }
    }

    private fun saveSettings() {
        val passwordJson = JSONObject()
        for ((name, password) in groupPasswords) {
            passwordJson.put(name, password)
        }

        preferences.edit()
            .putString("current_group", currentGroup)
            .putString("current_password", currentPassword)
            .putString("callsign", callsign)
            .putStringSet("owned_groups", ownedGroups.toSet())
            .putString("group_passwords", passwordJson.toString())
            .apply()
    }

    private fun setupRecyclerView() {
        adapter = ChatAdapter(messages) { path ->
            showImage(path)
        }

        rvMessages.layoutManager = LinearLayoutManager(this).apply {
            stackFromEnd = true
        }
        rvMessages.adapter = adapter
    }

    private fun setupButtons() {
        tvNetworkInfo.setOnClickListener { showGroupMembersDialog() }
        btnScanGroups.setOnClickListener { scanGroups() }
        btnCreateGroup.setOnClickListener { showGroupActionDialog() }
        btnSetCallsign.setOnClickListener { showCallsignDialog() }
        btnBgPtt.setOnClickListener { showBackgroundPttDialog() }
        btnRestore.setOnClickListener { showRestoreDialog() }
        btnDeleteGroup.setOnClickListener { deleteCurrentGroup() }
        btnSendText.setOnClickListener { sendText() }
        btnSendImage.setOnClickListener { chooseImage() }

        btnPtt.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (!hasAudioPermission()) {
                        checkPermissions()
                        return@setOnTouchListener true
                    }
                    startPtt()
                    true
                }

                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    view.performClick()
                    releasePtt()
                    true
                }

                else -> false
            }
        }

        btnPtt.setOnClickListener {
            if (!hasAudioPermission()) {
                checkPermissions()
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (!hasAudioPermission()) {
                checkPermissions()
                return true
            }
            if (event?.repeatCount == 0 && !isPttPressed) {
                startPtt()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            releasePtt()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun startPtt() {
        if (isPttPressed) return
        isPttPressed = true

        val intent = Intent(this, WalkieTalkieService::class.java).apply {
            action = WalkieTalkieService.ACTION_PTT_DOWN
        }
        startServiceSafe(intent)
        updatePttUi(true)
    }

    private fun releasePtt() {
        if (!isPttPressed && !WalkieTalkieService.isTransmitting) return
        isPttPressed = false

        val intent = Intent(this, WalkieTalkieService::class.java).apply {
            action = WalkieTalkieService.ACTION_PTT_UP
        }
        startServiceSafe(intent)
        updatePttUi(false)
    }

    private fun updatePttUi(active: Boolean) {
        isPttPressed = active
        if (active) {
            btnPtt.setBackgroundResource(R.drawable.ptt_button_active)
            btnPtt.text = "SPEAKING..."
        } else {
            btnPtt.setBackgroundResource(R.drawable.ptt_button_idle)
            btnPtt.text = "HOLD TO TALK / VOL+"
        }
    }

    private fun updateNetworkHeader(peerCount: Int) {
        val totalInGroup = peerCount + 1
        tvNetworkInfo.text = "Group: #$currentGroup  |  Members: $totalInGroup"
    }

    private fun showGroupMembersDialog() {
        val list = mutableListOf("$callsign (You)")
        list.addAll(currentMembers)

        AlertDialog.Builder(this)
            .setTitle("#$currentGroup (${list.size} members)")
            .setItems(list.toTypedArray(), null)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun updateGroupDeleteButton() {
        val canDelete = currentGroup != "Public" && ownedGroups.contains(currentGroup)
        btnDeleteGroup.visibility = if (canDelete) View.VISIBLE else View.GONE
    }

    private fun registerServiceReceiver() {
        val filter = IntentFilter().apply {
            addAction(WalkieTalkieService.EVENT_STATUS)
            addAction(WalkieTalkieService.EVENT_MESSAGE)
            addAction(WalkieTalkieService.EVENT_SPEAKER)
            addAction(WalkieTalkieService.EVENT_PEERS)
            addAction(WalkieTalkieService.EVENT_GROUPS)
            addAction(WalkieTalkieService.EVENT_PTT_STATE)
            addAction(WalkieTalkieService.EVENT_GROUP_DELETED)
        }

        ContextCompat.registerReceiver(
            this,
            serviceReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        receiverRegistered = true
    }

    private fun startServiceSafe(intent: Intent) {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (_: Exception) {
        }
    }

    private fun startWalkieService() {
        val intent = Intent(this, WalkieTalkieService::class.java).apply {
            action = WalkieTalkieService.ACTION_START
            putExtra(WalkieTalkieService.EXTRA_GROUP, currentGroup)
            putExtra(WalkieTalkieService.EXTRA_PASSWORD, currentPassword)
            putExtra(WalkieTalkieService.EXTRA_CALLSIGN, callsign)
        }
        startServiceSafe(intent)
        updateNetworkHeader(0)
    }

    private fun setServiceGroup() {
        val intent = Intent(this, WalkieTalkieService::class.java).apply {
            action = WalkieTalkieService.ACTION_SET_GROUP
            putExtra(WalkieTalkieService.EXTRA_GROUP, currentGroup)
            putExtra(WalkieTalkieService.EXTRA_PASSWORD, currentPassword)
        }
        startServiceSafe(intent)
        currentMembers.clear()
        updateNetworkHeader(0)
        updateGroupDeleteButton()
        saveSettings()
    }

    private fun checkPermissions() {
        val needed = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= 23 && !hasAudioPermission()) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }

        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        }

        if (Build.VERSION.SDK_INT >= 31) {
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT
            ).forEach { perm ->
                if (ContextCompat.checkSelfPermission(this, perm) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    needed.add(perm)
                }
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQUEST_PERMISSIONS)
        }
    }

    private fun hasAudioPermission(): Boolean {
        return Build.VERSION.SDK_INT < 23 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun isAccessibilityEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            ?: return false
        val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        return enabledServices.any {
            it.resolveInfo.serviceInfo.packageName == packageName &&
                it.resolveInfo.serviceInfo.name == PttAccessibilityService::class.java.name
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun updateBgPttButtonLabel() {
        val ready = isAccessibilityEnabled() && isIgnoringBatteryOptimizations()
        btnBgPtt.text = if (ready) "BG: ON" else "BG PTT"
    }

    private fun showBackgroundPttDialog() {
        val accStatus = if (isAccessibilityEnabled()) "Enabled" else "Disabled"
        val batStatus = if (isIgnoringBatteryOptimizations()) "Unrestricted" else "Optimized"

        val msg = "Background Volume-Up PTT: $accStatus\n" +
            "Battery Optimization: $batStatus\n\n" +
            "To hold Volume Up and talk while in another app or with screen off:\n" +
            "1. Enable 'Walkie-Talkie Volume Up PTT' in Accessibility.\n" +
            "2. Allow Unrestricted battery usage.\n" +
            "3. Keep Wi-Fi & Bluetooth ON for routerless Mesh."

        AlertDialog.Builder(this)
            .setTitle("Background & Volume-Up PTT")
            .setMessage(msg)
            .setPositiveButton("Accessibility Settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNeutralButton("Battery Settings") { _, _ ->
                if (Build.VERSION.SDK_INT >= 23) {
                    try {
                        val intent = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        )
                        startActivity(intent)
                    } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showRestoreDialog() {
        val options = arrayOf(
            "Restore previous messages (Auto-Backup)",
            "Export / Save backup file (.json)",
            "Import backup from file (.json)",
            "Clear chat screen"
        )

        AlertDialog.Builder(this)
            .setTitle("Messages Backup & Restore")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> restoreFromLocalArchive()
                    1 -> exportBackupFile()
                    2 -> importBackupFile()
                    3 -> clearChatScreen()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun restoreFromLocalArchive() {
        val file = File(filesDir, ARCHIVE_FILE)
        if (!file.exists()) {
            Toast.makeText(this, "No archived messages found", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val restored = parseMessagesJson(file.readText())
            if (restored.isEmpty()) {
                Toast.makeText(this, "No messages to restore", Toast.LENGTH_SHORT).show()
                return
            }
            mergeAndDisplayMessages(restored)
            Toast.makeText(this, "Restored ${restored.size} message(s)", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Restore failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun exportBackupFile() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "walkie_backup_${System.currentTimeMillis()}.json")
        }
        startActivityForResult(intent, REQUEST_EXPORT_BACKUP)
    }

    private fun importBackupFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQUEST_IMPORT_BACKUP)
    }

    private fun clearChatScreen() {
        messages.clear()
        adapter.replaceAll(messages)
        preferences.edit().putString(HISTORY_KEY, "[]").apply()
        Toast.makeText(this, "Chat cleared (use RESTORE to bring back)", Toast.LENGTH_SHORT).show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == REQUEST_PERMISSIONS) {
            if (!hasAudioPermission()) {
                Toast.makeText(
                    this,
                    "Microphone permission is required for voice",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                // Permission has now been granted; start the service while this Activity is visible.
                startWalkieService()
            }
        }
    }

    private fun sendText() {
        val text = etMessage.text.toString().trim()
        if (text.isBlank()) return

        val intent = Intent(this, WalkieTalkieService::class.java).apply {
            action = WalkieTalkieService.ACTION_SEND_TEXT
            putExtra(WalkieTalkieService.EXTRA_TEXT, text)
        }
        startServiceSafe(intent)
        etMessage.text.clear()
    }

    private fun chooseImage() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(intent, REQUEST_IMAGE)
    }

    @Deprecated("Deprecated by Android; kept for API 23 compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return

        when (requestCode) {
            REQUEST_IMAGE -> sendSelectedImage(uri)
            REQUEST_EXPORT_BACKUP -> writeBackupToUri(uri)
            REQUEST_IMPORT_BACKUP -> readBackupFromUri(uri)
        }
    }

    private fun writeBackupToUri(uri: Uri) {
        Thread {
            try {
                val archiveFile = File(filesDir, ARCHIVE_FILE)
                val payload = if (archiveFile.exists()) {
                    archiveFile.readText()
                } else {
                    encodeMessagesJson(messages).toString()
                }
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(payload.toByteArray(Charsets.UTF_8))
                }
                runOnUiThread {
                    Toast.makeText(this, "Backup saved", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Backup failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun readBackupFromUri(uri: Uri) {
        Thread {
            try {
                val text = contentResolver.openInputStream(uri)?.use {
                    it.bufferedReader(Charsets.UTF_8).readText()
                } ?: "[]"
                val imported = parseMessagesJson(text)
                runOnUiThread {
                    if (imported.isEmpty()) {
                        Toast.makeText(this, "No messages found in file", Toast.LENGTH_SHORT).show()
                    } else {
                        mergeAndDisplayMessages(imported)
                        Toast.makeText(
                            this,
                            "Restored ${imported.size} message(s)",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun sendSelectedImage(uri: Uri) {
        Thread {
            try {
                val input = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot open image")

                val original = input.use { BitmapFactory.decodeStream(it) }
                    ?: throw IllegalStateException("Invalid image")

                val maxSide = 1280
                val scale = minOf(1f, maxSide.toFloat() / maxOf(original.width, original.height))
                val width = (original.width * scale).toInt().coerceAtLeast(1)
                val height = (original.height * scale).toInt().coerceAtLeast(1)

                val bitmap = if (scale < 1f) {
                    Bitmap.createScaledBitmap(original, width, height, true)
                } else {
                    original
                }

                val output = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, 72, output)

                if (bitmap !== original) bitmap.recycle()
                original.recycle()

                val bytes = output.toByteArray()
                if (bytes.size > 2 * 1024 * 1024) {
                    throw IllegalStateException("Image is larger than 2 MB")
                }

                val previewFile = File(
                    ImageUtils.getImagesDir(this),
                    "sent_${System.currentTimeMillis()}.jpg"
                )
                previewFile.writeBytes(bytes)

                val intent = Intent(this, WalkieTalkieService::class.java).apply {
                    action = WalkieTalkieService.ACTION_SEND_IMAGE
                    putExtra(EXTRA_PREVIEW_PATH, previewFile.absolutePath)
                }

                runOnUiThread {
                    startServiceSafe(intent)
                    Toast.makeText(this, "Sending image...", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Image error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun scanGroups() {
        discoveredGroups.clear()
        val intent = Intent(this, WalkieTalkieService::class.java).apply {
            action = WalkieTalkieService.ACTION_SCAN_GROUPS
        }
        startServiceSafe(intent)
        Toast.makeText(this, "Searching for nearby groups...", Toast.LENGTH_SHORT).show()
    }

    private fun showScannedGroups() {
        val items = discoveredGroups.toMutableList()
        if (items.none { it.name == "Public" }) {
            items.add(0, DiscoveredGroupItem("Public", false, 0))
        }

        val labels = items.map { group ->
            val lock = if (group.isLocked) " 🔒" else ""
            val countText = if (group.count > 0) " (${group.count})" else ""
            "${group.name}$lock$countText"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Nearby groups")
            .setItems(labels) { _, which ->
                val chosen = items[which]
                if (chosen.name == "Public") {
                    joinGroup("Public", "")
                } else {
                    askGroupPassword(chosen.name)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun askGroupPassword(groupName: String) {
        val input = EditText(this).apply {
            hint = "Group password (if required)"
        }

        AlertDialog.Builder(this)
            .setTitle("Join $groupName")
            .setView(input)
            .setPositiveButton("Join") { _, _ ->
                joinGroup(groupName, input.text.toString())
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showGroupActionDialog() {
        if (ownedGroups.isEmpty()) {
            showCreateGroupDialog()
            return
        }

        val options = mutableListOf("Create new group")
        if (currentGroup != "Public" && ownedGroups.contains(currentGroup)) {
            options.add("Delete current group (#$currentGroup)")
        }
        options.add("Delete one of my groups")

        AlertDialog.Builder(this)
            .setTitle("Group options")
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Create new group" -> showCreateGroupDialog()
                    "Delete one of my groups" -> showDeleteOwnedGroupPicker()
                    else -> deleteCurrentGroup()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showDeleteOwnedGroupPicker() {
        val list = ownedGroups.sorted().toTypedArray()
        if (list.isEmpty()) return

        AlertDialog.Builder(this)
            .setTitle("Select group to delete")
            .setItems(list) { _, which ->
                confirmDeleteGroup(list[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showCreateGroupDialog() {
        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(40, 12, 40, 0)
        }

        val nameInput = EditText(this).apply { hint = "Group name" }
        val passwordInput = EditText(this).apply { hint = "Password (optional)" }

        layout.addView(nameInput)
        layout.addView(passwordInput)

        AlertDialog.Builder(this)
            .setTitle("Create group")
            .setView(layout)
            .setPositiveButton("Create") { _, _ ->
                val name = nameInput.text.toString().trim().take(40)
                val password = passwordInput.text.toString()

                if (name.isBlank()) {
                    Toast.makeText(this, "Enter a group name", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }

                ownedGroups.add(name)
                groupPasswords[name] = password
                joinGroup(name, password)
                saveSettings()

                Toast.makeText(this, "Group created", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun joinGroup(name: String, password: String) {
        currentGroup = name
        currentPassword = password
        setServiceGroup()
        Toast.makeText(this, "Joined #$currentGroup", Toast.LENGTH_SHORT).show()
    }

    private fun showCallsignDialog() {
        val input = EditText(this).apply {
            setText(callsign)
            hint = "Your callsign"
        }

        AlertDialog.Builder(this)
            .setTitle("Set callsign")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val newName = input.text.toString().trim().replace("|", "_").take(30)
                if (newName.isNotBlank()) {
                    callsign = newName
                    saveSettings()
                    startWalkieService()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addMessage(message: ChatMessage) {
        adapter.addMessage(message)
        if (adapter.itemCount > 0) {
            rvMessages.scrollToPosition(adapter.itemCount - 1)
        }
        appendToLocalArchive(message)
        saveHistory()
    }

    private fun encodeMessagesJson(list: List<ChatMessage>): JSONArray {
        val array = JSONArray()
        for (message in list) {
            array.put(
                JSONObject().apply {
                    put("sender", message.sender)
                    put("text", message.text ?: "")
                    put("imagePath", message.imagePath ?: "")
                    put("timestamp", message.timestamp)
                }
            )
        }
        return array
    }

    private fun parseMessagesJson(raw: String): List<ChatMessage> {
        val array = JSONArray(raw)
        val result = mutableListOf<ChatMessage>()
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            result.add(
                ChatMessage(
                    sender = item.optString("sender"),
                    text = item.optString("text").ifBlank { null },
                    imagePath = item.optString("imagePath").ifBlank { null },
                    timestamp = item.optLong("timestamp", System.currentTimeMillis())
                )
            )
        }
        return result
    }

    private fun appendToLocalArchive(message: ChatMessage) {
        try {
            val file = File(filesDir, ARCHIVE_FILE)
            val existing = if (file.exists()) {
                parseMessagesJson(file.readText()).toMutableList()
            } else {
                mutableListOf()
            }
            existing.add(message)
            val trimmed = existing.takeLast(1000)
            file.writeText(encodeMessagesJson(trimmed).toString())
        } catch (_: Exception) {
        }
    }

    private fun mergeAndDisplayMessages(restored: List<ChatMessage>) {
        val merged = (messages + restored)
            .distinctBy { "${it.timestamp}|${it.sender}|${it.text}|${it.imagePath}" }
            .sortedBy { it.timestamp }
            .takeLast(50)

        messages.clear()
        messages.addAll(merged)
        adapter.replaceAll(messages)
        if (adapter.itemCount > 0) {
            rvMessages.scrollToPosition(adapter.itemCount - 1)
        }
        saveHistory()
    }

    private fun saveHistory() {
        val array = encodeMessagesJson(messages.takeLast(50))
        preferences.edit().putString(HISTORY_KEY, array.toString()).apply()
    }

    private fun loadHistory() {
        val saved = preferences.getString(HISTORY_KEY, "[]") ?: "[]"
        try {
            val loaded = parseMessagesJson(saved)
            messages.clear()
            messages.addAll(loaded.takeLast(50))
            adapter.replaceAll(messages)
        } catch (_: Exception) {
        }
    }

    private fun showImage(path: String) {
        val bitmap = ImageUtils.decodeSampledBitmap(path, 1280, 1280)
        if (bitmap == null) {
            Toast.makeText(this, "Image file not found", Toast.LENGTH_SHORT).show()
            return
        }

        val imageView = android.widget.ImageView(this).apply {
            setImageBitmap(bitmap)
            adjustViewBounds = true
            setPadding(12, 12, 12, 12)
        }

        AlertDialog.Builder(this)
            .setView(imageView)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun deleteCurrentGroup() {
        if (currentGroup == "Public") {
            Toast.makeText(this, "Public group cannot be deleted", Toast.LENGTH_SHORT).show()
            return
        }

        if (!ownedGroups.contains(currentGroup)) {
            Toast.makeText(
                this,
                "Only the group creator can delete this group",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        confirmDeleteGroup(currentGroup)
    }

    private fun confirmDeleteGroup(groupName: String) {
        AlertDialog.Builder(this)
            .setTitle("Delete #$groupName?")
            .setMessage("Delete this group from your device and notify peers?")
            .setPositiveButton("Delete") { _, _ ->
                ownedGroups.remove(groupName)
                groupPasswords.remove(groupName)

                startServiceSafe(
                    Intent(this, WalkieTalkieService::class.java).apply {
                        action = WalkieTalkieService.ACTION_DELETE_GROUP
                        putExtra(WalkieTalkieService.EXTRA_GROUP, groupName)
                    }
                )

                if (currentGroup == groupName) {
                    currentGroup = "Public"
                    currentPassword = ""
                    currentMembers.clear()
                    updateNetworkHeader(0)
                    updateGroupDeleteButton()
                }
                saveSettings()
                Toast.makeText(this, "Group #$groupName deleted", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (currentGroup != "Public") {
            AlertDialog.Builder(this)
                .setTitle("Group options")
                .setItems(arrayOf("Return to Public", "Delete my group", "Cancel")) { _, which ->
                    when (which) {
                        0 -> joinGroup("Public", "")
                        1 -> deleteCurrentGroup()
                    }
                }
                .show()
        } else {
            super.onBackPressed()
        }
    }

    override fun onPause() {
        releasePtt()
        super.onPause()
    }

    override fun onDestroy() {
        releasePtt()
        if (receiverRegistered) {
            try {
                unregisterReceiver(serviceReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
        super.onDestroy()
    }
}
