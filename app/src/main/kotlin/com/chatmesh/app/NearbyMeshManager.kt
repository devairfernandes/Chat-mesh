package com.chatmesh.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.chatmesh.core.model.EncryptedEnvelope
import com.chatmesh.core.network.NearbyPeer
import com.chatmesh.core.network.PeerDiscovery
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.Collections

/**
 * Gerenciador real de Malha P2P local usando Google Nearby Connections (BLE + Wi-Fi Direct).
 * Estratégia P2P_CLUSTER: conecta múltiplos aparelhos próximos sem internet.
 *
 * Princípios:
 * - Nunca lê o conteúdo da mensagem: apenas transporta [EncryptedEnvelope] cifrados em E2EE v1.
 * - Anti-loop: mantém cache de `envelopeId` já vistos para não reencaminhar em círculo.
 * - Limite de saltos: respeita `maxHopCount` (padrão 2).
 * - Economia de bateria: pausa se bateria < 20% quando `restrictOnLowBattery` estiver ativo.
 */
class NearbyMeshManager(
    private val context: Context,
    private val onEnvelopeReceived: (envelope: EncryptedEnvelope, hopCount: Int) -> Unit
) : PeerDiscovery {

    private val client = Nearby.getConnectionsClient(context.applicationContext)
    private val strategy = Strategy.P2P_CLUSTER

    private val connectedEndpoints = mutableSetOf<String>()
    private val seenEnvelopeIds = Collections.newSetFromMap(
        object : LinkedHashMap<String, Boolean>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
                size > 500
        }
    )

    private val _discoveredPeers = MutableStateFlow<List<NearbyPeer>>(emptyList())
    override val discoveredPeers: Flow<List<NearbyPeer>> = _discoveredPeers.asStateFlow()

    private val _connectedPeerCount = MutableStateFlow(0)
    val connectedPeerCount: Flow<Int> = _connectedPeerCount.asStateFlow()

    @Volatile
    private var isRunning = false

    @Volatile
    private var localEndpointName: String = "chatmesh-node"

    @Volatile
    private var maxHopCount: Int = 2

    fun configure(endpointName: String, maxHops: Int) {
        localEndpointName = endpointName.take(24).ifBlank { "chatmesh-node" }
        maxHopCount = maxHops.coerceIn(1, 4)
    }

    fun isBatteryTooLow(): Boolean {
        val intent: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        if (charging || level < 0 || scale <= 0) return false
        return (level * 100 / scale) < 20
    }

    override suspend fun startDiscovery() {
        if (isRunning) return
        isRunning = true

        val advOptions = AdvertisingOptions.Builder().setStrategy(strategy).build()
        val discOptions = DiscoveryOptions.Builder().setStrategy(strategy).build()

        runCatching {
            client.startAdvertising(
                localEndpointName,
                SERVICE_ID,
                connectionLifecycleCallback,
                advOptions
            )
        }
        runCatching {
            client.startDiscovery(
                SERVICE_ID,
                endpointDiscoveryCallback,
                discOptions
            )
        }
    }

    override suspend fun stopDiscovery() {
        if (!isRunning && connectedEndpoints.isEmpty()) return
        isRunning = false
        runCatching { client.stopAdvertising() }
        runCatching { client.stopDiscovery() }
        runCatching { client.stopAllEndpoints() }
        connectedEndpoints.clear()
        _discoveredPeers.value = emptyList()
        _connectedPeerCount.value = 0
    }

    override suspend fun forwardEnvelope(peerId: String, envelope: EncryptedEnvelope): Result<Unit> =
        runCatching {
            sendEnvelopeInternal(envelope, hopCount = 1, targetEndpoints = setOf(peerId))
        }

    fun broadcastEnvelope(envelope: EncryptedEnvelope, hopCount: Int = 0): Boolean {
        if (!isRunning || connectedEndpoints.isEmpty()) return false
        if (hopCount > maxHopCount) return false
        synchronized(seenEnvelopeIds) {
            seenEnvelopeIds.add(envelope.envelopeId)
        }
        sendEnvelopeInternal(envelope, hopCount, connectedEndpoints.toSet())
        return true
    }

    private fun sendEnvelopeInternal(
        envelope: EncryptedEnvelope,
        hopCount: Int,
        targetEndpoints: Set<String>
    ) {
        if (targetEndpoints.isEmpty()) return
        val json = JSONObject().apply {
            put("envelopeId", envelope.envelopeId)
            put("conversationId", envelope.conversationId)
            put("senderDeviceId", envelope.senderDeviceId)
            put("senderUserId", envelope.senderUserId)
            put("recipientUserId", envelope.recipientUserId)
            put("protocolVersion", envelope.protocolVersion)
            put("ciphertextBase64", envelope.ciphertextBase64)
            put("createdAtMillis", envelope.createdAtMillis)
            put("expiresAtMillis", envelope.expiresAtMillis)
            put("hopCount", hopCount)
        }
        val payload = Payload.fromBytes(json.toString().toByteArray(Charsets.UTF_8))
        targetEndpoints.forEach { endpointId ->
            runCatching { client.sendPayload(endpointId, payload) }
        }
    }

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            val current = _discoveredPeers.value.filterNot { it.peerId == endpointId }
            _discoveredPeers.value = current + NearbyPeer(
                peerId = endpointId,
                signalStrengthDbm = -50,
                supportsRelay = true
            )
            // Conecta automaticamente em malha P2P quando ambos estão com o toggle ligado
            runCatching {
                client.requestConnection(localEndpointName, endpointId, connectionLifecycleCallback)
            }
        }

        override fun onEndpointLost(endpointId: String) {
            _discoveredPeers.value = _discoveredPeers.value.filterNot { it.peerId == endpointId }
        }
    }

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, connectionInfo: ConnectionInfo) {
            // Aceita conexão P2P local (os envelopes dentro já estão cifrados em E2EE v1)
            runCatching {
                client.acceptConnection(endpointId, payloadCallback)
            }
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            if (result.status.statusCode == ConnectionsStatusCodes.STATUS_OK) {
                connectedEndpoints.add(endpointId)
                _connectedPeerCount.value = connectedEndpoints.size
            } else {
                connectedEndpoints.remove(endpointId)
                _connectedPeerCount.value = connectedEndpoints.size
            }
        }

        override fun onDisconnected(endpointId: String) {
            connectedEndpoints.remove(endpointId)
            _connectedPeerCount.value = connectedEndpoints.size
            _discoveredPeers.value = _discoveredPeers.value.filterNot { it.peerId == endpointId }
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            val bytes = payload.asBytes() ?: return
            runCatching {
                val obj = JSONObject(String(bytes, Charsets.UTF_8))
                val envelopeId = obj.getString("envelopeId")
                val alreadySeen = synchronized(seenEnvelopeIds) {
                    if (seenEnvelopeIds.contains(envelopeId)) true else {
                        seenEnvelopeIds.add(envelopeId)
                        false
                    }
                }
                if (alreadySeen) return@runCatching

                val hopCount = obj.optInt("hopCount", 0)
                val envelope = EncryptedEnvelope(
                    envelopeId = envelopeId,
                    conversationId = obj.optString("conversationId", ""),
                    senderDeviceId = obj.optString("senderDeviceId", ""),
                    senderUserId = obj.getString("senderUserId"),
                    recipientUserId = obj.getString("recipientUserId"),
                    protocolVersion = obj.optInt("protocolVersion", 1),
                    ciphertextBase64 = obj.getString("ciphertextBase64"),
                    createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis()),
                    expiresAtMillis = obj.optLong("expiresAtMillis", System.currentTimeMillis() + 86_400_000L)
                )

                onEnvelopeReceived(envelope, hopCount)

                // Se não passou do limite de saltos, repassa para outros pares próximos (multi-hop)
                if (hopCount < maxHopCount) {
                    val others = connectedEndpoints.filterNot { it == endpointId }.toSet()
                    if (others.isNotEmpty()) {
                        sendEnvelopeInternal(envelope, hopCount + 1, others)
                    }
                }
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            // Nenhum progresso extra necessário para envelopes leves no MVP
        }
    }

    companion object {
        const val SERVICE_ID = "com.chatmesh.app.mesh.v1"
    }
}
