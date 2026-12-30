package com.chatmesh.core.network

import com.chatmesh.core.crypto.KeyBundle
import com.chatmesh.core.model.EncryptedEnvelope
import com.chatmesh.core.model.User
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Implementação em memória do relay para execução local do MVP sem depender de servidor ativo.
 * Simula exatamente a regra do backend: armazena envelopes cifrados até ACK ou expiração.
 */
class InMemoryRelayClient : RelayClient {

    private val mutex = Mutex()
    private val keyBundles = mutableMapOf<String, KeyBundle>()
    private val users = mutableMapOf<String, User>()
    private val pendingQueue = mutableListOf<EncryptedEnvelope>()

    override suspend fun registerAccount(user: User, keyBundle: KeyBundle): Result<Unit> =
        mutex.withLock {
            users[user.id] = user
            keyBundles[user.id] = keyBundle
            Result.success(Unit)
        }

    override suspend fun fetchPublicKeyBundle(userId: String): Result<KeyBundle?> =
        mutex.withLock {
            Result.success(keyBundles[userId])
        }

    override suspend fun sendEnvelope(envelope: EncryptedEnvelope): Result<Unit> =
        mutex.withLock {
            purgeExpiredLocked()
            pendingQueue.add(envelope)
            Result.success(Unit)
        }

    override suspend fun fetchPendingEnvelopes(recipientUserId: String): Result<List<EncryptedEnvelope>> =
        mutex.withLock {
            purgeExpiredLocked()
            val pending = pendingQueue.filter { it.recipientUserId == recipientUserId }
            Result.success(pending)
        }

    override suspend fun acknowledgeDelivered(envelopeIds: List<String>): Result<Unit> =
        mutex.withLock {
            val idSet = envelopeIds.toSet()
            pendingQueue.removeAll { it.envelopeId in idSet }
            Result.success(Unit)
        }

    private fun purgeExpiredLocked() {
        val now = System.currentTimeMillis()
        pendingQueue.removeAll { it.expiresAtMillis <= now }
    }
}
