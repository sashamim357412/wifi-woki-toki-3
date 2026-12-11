package com.example.hotspotwalkietalkie

import android.content.Context
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.nio.ByteBuffer
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class MeshManager(
    private val context: Context,
    private val serviceId: String,
    private val onPacketReceived: (String, Byte, ByteArray) -> Unit,
    private val onMeshPeersChanged: (Int) -> Unit,
    private val onStatus: (String) -> Unit
) {

    companion object {
        const val TYPE_CONTROL: Byte = 1
        const val TYPE_AUDIO: Byte = 2
        private const val MAGIC: Byte = 0x4D
        private const val DEFAULT_TTL: Byte = 4
    }

    private val client: ConnectionsClient = Nearby.getConnectionsClient(context)
    private val running = AtomicBoolean(false)
    private val localNodeName = UUID.randomUUID().toString().take(8)
    private val msgCounter = AtomicLong(System.currentTimeMillis() shl 16)

    private val connectedEndpoints = ConcurrentHashMap<String, String>()
    private val pendingEndpoints = ConcurrentHashMap<String, Boolean>()

    private val seenMessages = Collections.synchronizedSet(
        object : LinkedHashSet<Long>() {
            override fun add(element: Long): Boolean {
                if (size > 800) {
                    val it = iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
                return super.add(element)
            }
        }
    )

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (payload.type != Payload.Type.BYTES) return
            val raw = payload.asBytes() ?: return
            if (raw.size < 11) return

            val bb = ByteBuffer.wrap(raw)
            val magic = bb.get()
            if (magic != MAGIC) return

            val msgId = bb.long
            val ttl = bb.get()
            val pktType = bb.get()

            if (!seenMessages.add(msgId)) return

            val body = ByteArray(bb.remaining())
            bb.get(body)

            onPacketReceived(endpointId, pktType, body)

            if (ttl > 1) {
                val nextTtl = (ttl - 1).toByte()
                val relay = ByteBuffer.allocate(11 + body.size)
                    .put(MAGIC)
                    .putLong(msgId)
                    .put(nextTtl)
                    .put(pktType)
                    .put(body)
                    .array()
                sendRawToPeers(relay, excludeEndpointId = endpointId)
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            // Bytes payloads arrive atomically
        }
    }

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            try {
                client.acceptConnection(endpointId, payloadCallback)
            } catch (_: Exception) {
            }
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            pendingEndpoints.remove(endpointId)
            when (result.status.statusCode) {
                ConnectionsStatusCodes.STATUS_OK -> {
                    connectedEndpoints[endpointId] = endpointId
                    onMeshPeersChanged(connectedEndpoints.size)
                    onStatus("Mesh connected (${connectedEndpoints.size} node(s))")
                }

                ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED,
                ConnectionsStatusCodes.STATUS_ERROR -> {
                    connectedEndpoints.remove(endpointId)
                    onMeshPeersChanged(connectedEndpoints.size)
                }
            }
        }

        override fun onDisconnected(endpointId: String) {
            pendingEndpoints.remove(endpointId)
            connectedEndpoints.remove(endpointId)
            onMeshPeersChanged(connectedEndpoints.size)
        }
    }

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            if (connectedEndpoints.containsKey(endpointId) ||
                pendingEndpoints.putIfAbsent(endpointId, true) != null
            ) {
                return
            }

            client.requestConnection(localNodeName, endpointId, connectionLifecycleCallback)
                .addOnFailureListener {
                    pendingEndpoints.remove(endpointId)
                }
        }

        override fun onEndpointLost(endpointId: String) {
            pendingEndpoints.remove(endpointId)
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val advOptions = AdvertisingOptions.Builder()
            .setStrategy(Strategy.P2P_CLUSTER)
            .build()

        val discOptions = DiscoveryOptions.Builder()
            .setStrategy(Strategy.P2P_CLUSTER)
            .build()

        client.startAdvertising(
            localNodeName,
            serviceId,
            connectionLifecycleCallback,
            advOptions
        ).addOnFailureListener { e ->
            if (running.get()) {
                onStatus("Mesh advertise: ${e.message}")
            }
        }

        client.startDiscovery(
            serviceId,
            endpointDiscoveryCallback,
            discOptions
        ).addOnFailureListener { e ->
            if (running.get()) {
                onStatus("Mesh discovery: ${e.message}")
            }
        }
    }

    fun restartDiscovery() {
        if (!running.get()) return
        try {
            client.stopAdvertising()
            client.stopDiscovery()
        } catch (_: Exception) {
        }
        running.set(false)
        start()
    }

    fun stop() {
        running.set(false)
        try {
            client.stopAdvertising()
            client.stopDiscovery()
            client.stopAllEndpoints()
        } catch (_: Exception) {
        }
        connectedEndpoints.clear()
        pendingEndpoints.clear()
        onMeshPeersChanged(0)
    }

    fun sendPacket(pktType: Byte, body: ByteArray) {
        if (!running.get() || connectedEndpoints.isEmpty()) return

        val msgId = msgCounter.incrementAndGet()
        seenMessages.add(msgId)

        val packet = ByteBuffer.allocate(11 + body.size)
            .put(MAGIC)
            .putLong(msgId)
            .put(DEFAULT_TTL)
            .put(pktType)
            .put(body)
            .array()

        sendRawToPeers(packet, excludeEndpointId = null)
    }

    private fun sendRawToPeers(data: ByteArray, excludeEndpointId: String?) {
        val targets = connectedEndpoints.keys.filter { it != excludeEndpointId }
        if (targets.isEmpty()) return
        try {
            client.sendPayload(targets, Payload.fromBytes(data))
        } catch (_: Exception) {
        }
    }

    fun connectedCount(): Int = connectedEndpoints.size
}
