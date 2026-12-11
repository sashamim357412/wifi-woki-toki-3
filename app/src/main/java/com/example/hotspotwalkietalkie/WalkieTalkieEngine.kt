package com.example.hotspotwalkietalkie

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class WalkieTalkieEngine(
    private val context: Context,
    private val onSpeakerState: (Boolean, String?) -> Unit,
    private val onPeersUpdate: (Int, List<String>) -> Unit,
    private val onNewMessage: (ChatMessage) -> Unit,
    private val onGroupsUpdate: () -> Unit,
    private val onGroupDeletedByCreator: (String) -> Unit,
    private val onStatus: (String) -> Unit
) {

    data class PeerInfo(
        val callsign: String,
        val lastSeen: Long
    )

    @Volatile
    var callsign: String = Build.MODEL.replace("|", "_")

    @Volatile
    var currentGroup: String = "Public"
        private set

    @Volatile
    private var groupPassword: String = ""

    val isGroupLocked: Boolean
        get() = groupPassword.isNotBlank()

    private val running = AtomicBoolean(false)
    private val transmitting = AtomicBoolean(false)

    private val controlPort = 45454
    private val audioPort = 45455
    private val sampleRate = 16000

    @Volatile
    private var controlSocket: DatagramSocket? = null

    @Volatile
    private var audioSocket: DatagramSocket? = null

    @Volatile
    private var audioTrackRef: AudioTrack? = null

    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val peers = ConcurrentHashMap<String, PeerInfo>()
    private val groups = ConcurrentHashMap<String, GroupInfo>()

    private val imageParts = ConcurrentHashMap<String, ConcurrentHashMap<Int, ByteArray>>()
    private val imageTotals = ConcurrentHashMap<String, Int>()
    private val imagePartTimes = ConcurrentHashMap<String, Long>()

    private val secureRandom = SecureRandom()

    @Volatile
    private var cachedKeyTag: String? = null

    @Volatile
    private var cachedKeySpec: SecretKeySpec? = null

    private val meshManager = MeshManager(
        context = context,
        serviceId = context.packageName,
        onPacketReceived = { endpointId, pktType, body ->
            when (pktType) {
                MeshManager.TYPE_CONTROL -> {
                    handleControlJson("mesh:$endpointId", String(body, Charsets.UTF_8))
                }
                MeshManager.TYPE_AUDIO -> {
                    handleAudioPacket(body)
                }
            }
        },
        onMeshPeersChanged = { count ->
            if (count > 0) {
                Thread { sendHello() }.start()
            }
            notifyPeersChanged()
        },
        onStatus = onStatus
    )

    fun start() {
        if (!running.compareAndSet(false, true)) return

        try {
            acquireWifiLocks()

            controlSocket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(controlPort))
                broadcast = true
                soTimeout = 1500
            }

            audioSocket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(audioPort))
                broadcast = true
                soTimeout = 1000
            }

            Thread({ receiveControlLoop() }, "walkie-control-rx").start()
            Thread({ receiveAudioLoop() }, "walkie-audio-rx").start()
            Thread({ heartbeatLoop() }, "walkie-heartbeat").start()

            meshManager.start()

            onStatus("Wi-Fi LAN & Routerless Mesh active")
        } catch (e: Exception) {
            running.set(false)
            releaseWifiLocks()

            controlSocket?.close()
            audioSocket?.close()
            controlSocket = null
            audioSocket = null

            onStatus("Network start failed: ${e.message}")
        }
    }

    fun stop() {
        running.set(false)
        stopTransmitting()

        meshManager.stop()

        controlSocket?.close()
        audioSocket?.close()
        controlSocket = null
        audioSocket = null

        releaseWifiLocks()
        onSpeakerState(false, null)
    }

    fun restartMesh() {
        meshManager.restartDiscovery()
        Thread { sendHello() }.start()
    }

    private fun notifyPeersChanged() {
        val names = peers.values.map { it.callsign }.sorted()
        onPeersUpdate(peers.size, names)
    }

    private fun acquireWifiLocks() {
        try {
            val wifiManager =
                context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    ?: return

            if (multicastLock == null) {
                multicastLock = wifiManager.createMulticastLock("HotspotWalkie::Multicast").apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }

            if (wifiLock == null) {
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= 29) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wifiManager.createWifiLock(mode, "HotspotWalkie::WifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWifiLocks() {
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
    }

    fun setGroup(name: String, password: String) {
        currentGroup = name.trim()
            .ifBlank { "Public" }
            .take(40)

        groupPassword = password
        cachedKeyTag = null
        cachedKeySpec = null

        peers.clear()
        notifyPeersChanged()

        Thread { sendHello() }.start()
        onStatus("Joined #$currentGroup")
    }

    fun deleteGroup(name: String) {
        groups.remove(name)
        Thread {
            try {
                val json = JSONObject().apply {
                    put("type", "GROUP_DELETE")
                    put("group", name)
                    put("locked", false)
                    put("sender", callsign)
                }.toString()
                sendControl(json)
            } catch (_: Exception) {
            }
        }.start()
    }

    fun getScannedGroups(): List<GroupInfo> {
        return groups.values
            .filter { System.currentTimeMillis() - it.lastSeen < 15000 }
            .sortedBy { it.name.lowercase() }
    }

    fun sendTextToPeers(text: String) {
        if (text.isBlank()) return

        onNewMessage(ChatMessage("$callsign (You)", text = text))

        Thread {
            try {
                val data = encrypt(text.toByteArray(Charsets.UTF_8))

                val json = JSONObject().apply {
                    put("type", "TEXT")
                    put("group", currentGroup)
                    put("locked", isGroupLocked)
                    put("sender", callsign)
                    put("data", Base64.encodeToString(data, Base64.NO_WRAP))
                }.toString()

                sendControl(json)
            } catch (e: Exception) {
                onStatus("Message send failed: ${e.message}")
            }
        }.start()
    }

    fun sendImageToPeers(bytes: ByteArray, previewPath: String) {
        onNewMessage(ChatMessage("$callsign (You)", imagePath = previewPath))

        Thread {
            try {
                val encrypted = encrypt(bytes)
                val id = UUID.randomUUID().toString()
                val chunkSize = 4800
                val total = (encrypted.size + chunkSize - 1) / chunkSize

                for (index in 0 until total) {
                    val start = index * chunkSize
                    val end = minOf(start + chunkSize, encrypted.size)
                    val part = encrypted.copyOfRange(start, end)

                    val json = JSONObject().apply {
                        put("type", "IMG")
                        put("group", currentGroup)
                        put("locked", isGroupLocked)
                        put("sender", callsign)
                        put("id", id)
                        put("idx", index)
                        put("total", total)
                        put("data", Base64.encodeToString(part, Base64.NO_WRAP))
                    }.toString()

                    sendControl(json)
                    Thread.sleep(15)
                }
            } catch (e: Exception) {
                onStatus("Image send failed: ${e.message}")
            }
        }.start()
    }

    private fun sendBroadcastPacket(socket: DatagramSocket?, data: ByteArray, port: Int) {
        if (socket == null) return
        for (addr in broadcastAddresses()) {
            try {
                socket.send(DatagramPacket(data, data.size, addr, port))
            } catch (_: Exception) {
            }
        }
    }

    private fun sendControl(json: String) {
        try {
            val data = json.toByteArray(Charsets.UTF_8)
            sendBroadcastPacket(controlSocket, data, controlPort)
            meshManager.sendPacket(MeshManager.TYPE_CONTROL, data)
        } catch (e: Exception) {
            if (running.get()) {
                onStatus("Network send failed: ${e.message}")
            }
        }
    }

    private fun sendHello() {
        try {
            val json = JSONObject().apply {
                put("type", "HELLO")
                put("group", currentGroup)
                put("locked", isGroupLocked)
                put("sender", callsign)
            }
            sendControl(json.toString())
        } catch (_: Exception) {
        }
    }

    private fun heartbeatLoop() {
        while (running.get()) {
            try {
                sendHello()

                val now = System.currentTimeMillis()

                peers.forEach { (ip, info) ->
                    if (now - info.lastSeen > 9000) peers.remove(ip)
                }

                groups.forEach { (name, info) ->
                    if (now - info.lastSeen > 30000) groups.remove(name)
                }

                imagePartTimes.forEach { (id, ts) ->
                    if (now - ts > 30000) {
                        imageParts.remove(id)
                        imageTotals.remove(id)
                        imagePartTimes.remove(id)
                    }
                }

                notifyPeersChanged()
                onGroupsUpdate()

                Thread.sleep(2500)
            } catch (_: Exception) {
                if (running.get()) {
                    try {
                        Thread.sleep(500)
                    } catch (_: InterruptedException) {
                    }
                }
            }
        }
    }

    private fun receiveControlLoop() {
        val buffer = ByteArray(16384)

        while (running.get()) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                controlSocket?.receive(packet) ?: continue

                val ip = packet.address.hostAddress ?: continue
                if (ip in localAddresses()) continue

                val jsonString = String(packet.data, 0, packet.length, Charsets.UTF_8)
                handleControlJson(ip, jsonString)
            } catch (_: java.net.SocketTimeoutException) {
            } catch (e: Exception) {
                if (running.get()) {
                    onStatus("Receive warning: ${e.message}")
                }
            }
        }
    }

    private fun handleControlJson(peerKey: String, jsonString: String) {
        try {
            val json = JSONObject(jsonString)

            val group = json.optString("group", "Public")
            val locked = json.optBoolean("locked", false)
            val sender = json.optString("sender", peerKey)
            val type = json.optString("type")

            if (type == "GROUP_DELETE") {
                groups.remove(group)
                onGroupsUpdate()
                if (group == currentGroup && group != "Public") {
                    onGroupDeletedByCreator(group)
                }
                return
            }

            if (type == "HELLO") {
                val info = groups.getOrPut(group) { GroupInfo(group, locked) }
                info.peerIps.add(peerKey)
                info.lastSeen = System.currentTimeMillis()
                onGroupsUpdate()
            }

            if (group != currentGroup || locked != isGroupLocked) return

            peers[peerKey] = PeerInfo(sender, System.currentTimeMillis())
            notifyPeersChanged()

            when (type) {
                "TEXT" -> {
                    val encrypted = Base64.decode(json.getString("data"), Base64.NO_WRAP)
                    val clear = decrypt(encrypted) ?: return
                    onNewMessage(ChatMessage(sender, text = String(clear, Charsets.UTF_8)))
                }

                "IMG" -> receiveImage(json, sender)
            }
        } catch (_: Exception) {
        }
    }

    private fun receiveImage(json: JSONObject, sender: String) {
        val id = json.getString("id")
        val index = json.getInt("idx")
        val total = json.getInt("total")

        if (total !in 1..500 || index !in 0 until total) return

        val map = imageParts.getOrPut(id) { ConcurrentHashMap() }
        map[index] = Base64.decode(json.getString("data"), Base64.NO_WRAP)
        imageTotals[id] = total
        imagePartTimes[id] = System.currentTimeMillis()

        if (map.size == total) {
            val output = ByteArrayOutputStream()
            for (i in 0 until total) {
                val part = map[i] ?: return
                output.write(part)
            }

            imageParts.remove(id)
            imageTotals.remove(id)
            imagePartTimes.remove(id)

            val clear = decrypt(output.toByteArray()) ?: return
            val file = File(
                ImageUtils.getImagesDir(context),
                "received_${System.currentTimeMillis()}.jpg"
            )
            file.writeBytes(clear)

            onNewMessage(ChatMessage(sender, imagePath = file.absolutePath))
        }
    }

    @SuppressLint("MissingPermission")
    fun startTransmitting() {
        if (!running.get()) return
        if (!transmitting.compareAndSet(false, true)) return

        Thread {
            var recorder: AudioRecord? = null
            try {
                val min = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4096)

                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    min
                )

                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("Microphone unavailable")
                }

                recorder.startRecording()
                val buffer = ByteArray(640)

                while (running.get() && transmitting.get()) {
                    val count = recorder.read(buffer, 0, buffer.size)
                    if (count > 0) {
                        val header = "$currentGroup|$callsign".toByteArray(Charsets.UTF_8)
                        val audio = encrypt(buffer.copyOf(count))

                        val packetData = ByteBuffer.allocate(2 + header.size + audio.size)
                            .putShort(header.size.toShort())
                            .put(header)
                            .put(audio)
                            .array()

                        sendBroadcastPacket(audioSocket, packetData, audioPort)
                        meshManager.sendPacket(MeshManager.TYPE_AUDIO, packetData)
                    }
                }
            } catch (e: Exception) {
                onStatus("Microphone error: ${e.message}")
            } finally {
                try {
                    recorder?.stop()
                } catch (_: Exception) {
                }
                recorder?.release()
                transmitting.set(false)
            }
        }.start()
    }

    fun stopTransmitting() {
        transmitting.set(false)
    }

    private fun createAudioTrack(min: Int): AudioTrack {
        return if (Build.VERSION.SDK_INT >= 23) {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(min)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(
                AudioManager.STREAM_VOICE_CALL,
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                min,
                AudioTrack.MODE_STREAM
            )
        }
    }

    private fun receiveAudioLoop() {
        var track: AudioTrack? = null
        try {
            val min = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            val audioTrack = createAudioTrack(min)
            track = audioTrack
            audioTrackRef = audioTrack

            if (audioTrack.state != AudioTrack.STATE_INITIALIZED) {
                throw IllegalStateException("Audio output unavailable")
            }

            audioTrack.play()
            val buffer = ByteArray(4096)

            while (running.get()) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    audioSocket?.receive(packet) ?: continue

                    val senderIp = packet.address.hostAddress ?: continue
                    if (senderIp in localAddresses() || packet.length < 4) continue

                    handleAudioPacket(packet.data.copyOf(packet.length))
                } catch (_: java.net.SocketTimeoutException) {
                    onSpeakerState(false, null)
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                onStatus("Audio receiver: ${e.message}")
            }
        } finally {
            audioTrackRef = null
            try {
                track?.stop()
            } catch (_: Exception) {
            }
            track?.release()
            onSpeakerState(false, null)
        }
    }

    private fun handleAudioPacket(packetData: ByteArray) {
        if (packetData.size < 4) return
        val audioTrack = audioTrackRef ?: return

        val bb = ByteBuffer.wrap(packetData)
        val headerSize = bb.short.toInt() and 0xffff
        if (headerSize <= 0 || headerSize > bb.remaining()) return

        val header = ByteArray(headerSize)
        bb.get(header)

        val parts = String(header, Charsets.UTF_8).split("|", limit = 2)
        if (parts.size != 2 || parts[0] != currentGroup) return

        val encrypted = ByteArray(bb.remaining())
        bb.get(encrypted)

        val pcm = decrypt(encrypted) ?: return
        synchronized(audioTrack) {
            audioTrack.write(pcm, 0, pcm.size)
        }
        onSpeakerState(true, parts[1])
    }

    private fun encrypt(input: ByteArray): ByteArray {
        if (groupPassword.isBlank()) return input

        val nonce = ByteArray(12).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(), GCMParameterSpec(128, nonce))
        return nonce + cipher.doFinal(input)
    }

    private fun decrypt(input: ByteArray): ByteArray? {
        if (groupPassword.isBlank()) return input
        if (input.size < 28) return null

        return try {
            val nonce = input.copyOfRange(0, 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, nonce))
            cipher.doFinal(input.copyOfRange(12, input.size))
        } catch (_: Exception) {
            null
        }
    }

    private fun key(): SecretKeySpec {
        val tag = "HotspotWalkie|$currentGroup|$groupPassword"
        val existing = cachedKeySpec
        if (existing != null && cachedKeyTag == tag) {
            return existing
        }

        val digest = MessageDigest.getInstance("SHA-256")
        val keyBytes = digest.digest(tag.toByteArray(Charsets.UTF_8))
        return SecretKeySpec(keyBytes, "AES").also {
            cachedKeyTag = tag
            cachedKeySpec = it
        }
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val result = linkedSetOf<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    ifaceAddr.broadcast?.let { result.add(it) }
                }
            }
        } catch (_: Exception) {
        }
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        return result.toList()
    }

    private fun localAddresses(): Set<String> {
        val result = mutableSetOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val addresses = interfaces.nextElement().inetAddresses
                while (addresses.hasMoreElements()) {
                    result.add(addresses.nextElement().hostAddress ?: "")
                }
            }
        } catch (_: Exception) {
        }
        return result
    }
}
