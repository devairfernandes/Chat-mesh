package com.chatmesh.core.network

import com.chatmesh.core.model.EncryptedEnvelope
import kotlinx.coroutines.flow.Flow

/**
 * Representa um aparelho próximo descoberto em malha P2P (Fase 3 futura).
 */
data class NearbyPeer(
    val peerId: String,
    val signalStrengthDbm: Int,
    val supportsRelay: Boolean
)

/**
 * Interface reservada para descoberta opcional entre aparelhos próximos
 * (ex.: Bluetooth LE, Wi-Fi Direct ou Nearby Connections).
 *
 * Não está ativa no MVP para manter o app simples, previsível em bateria e dados móveis.
 */
interface PeerDiscovery {
    val discoveredPeers: Flow<List<NearbyPeer>>
    suspend fun startDiscovery()
    suspend fun stopDiscovery()
    suspend fun forwardEnvelope(peerId: String, envelope: EncryptedEnvelope): Result<Unit>
}
