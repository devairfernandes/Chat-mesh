package com.chatmesh.app

import com.chatmesh.core.crypto.E2eeCryptoEngine
import com.chatmesh.core.crypto.EncryptedPayload
import com.chatmesh.core.model.Conversation
import com.chatmesh.core.model.DeviceIdentity
import com.chatmesh.core.model.EncryptedEnvelope
import com.chatmesh.core.model.MeshSettings
import com.chatmesh.core.model.Message
import com.chatmesh.core.model.MessageStatus
import com.chatmesh.core.model.User
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import java.util.UUID

/**
 * Container manual de dependências usando E2EE real (ECDH P-256 + HKDF-SHA256 + AES-256-GCM)
 * e autenticação ECDSA no relay em https://relay.sentineldns.net.
 */
class AppContainer(
    val cryptoEngine: E2eeCryptoEngine = E2eeCryptoEngine(),
    val relayClient: HttpRelayClient = HttpRelayClient(),
    val localStore: SharedPreferencesLocalStore,
    private val onIncomingMessageNotification: ((conversationId: String, senderName: String, preview: String) -> Unit)? = null
) {
    @Volatile
    var activeConversationId: String? = null

    @Volatile
    var isAppInForeground: Boolean = true

    var meshManager: NearbyMeshManager? = null

    val meshConnectedPeerCount: Flow<Int>
        get() = meshManager?.connectedPeerCount ?: MutableStateFlow(0).asStateFlow()

    suspend fun handleIncomingMeshEnvelope(envelope: EncryptedEnvelope) {
        val identity = localStore.deviceIdentity.first() ?: return
        if (envelope.recipientUserId != identity.userId) return
        processIncomingEnvelope(identity, envelope, viaMesh = true)
    }
    val deviceIdentity: Flow<DeviceIdentity?> = localStore.deviceIdentity
    val conversations: Flow<List<Conversation>> = localStore.conversations
    val settings: Flow<MeshSettings> = localStore.settings

    private val _directoryUsers = MutableStateFlow<List<User>>(emptyList())
    val directoryUsers: Flow<List<User>> = _directoryUsers.asStateFlow()

    private val _isLoadingDirectory = MutableStateFlow(false)
    val isLoadingDirectory: Flow<Boolean> = _isLoadingDirectory.asStateFlow()

    init {
        val existingIdentity = localStore.currentIdentitySnapshot
        val existingPrivateKey = localStore.loadPrivateKey()
        if (existingIdentity != null && existingPrivateKey != null) {
            runCatching {
                cryptoEngine.importPrivateKey(existingIdentity.userId, existingPrivateKey)
                bindRelayAuth(existingIdentity.userId)
            }
        }
    }

    private fun bindRelayAuth(userId: String) {
        relayClient.configureAuth(userId) { method, path, ts, body ->
            cryptoEngine.signRelayRequest(userId, method, path, ts, body)
        }
    }

    fun observeMessages(conversationId: String): Flow<List<Message>> =
        localStore.observeMessages(conversationId)

    suspend fun refreshDirectory() {
        val myId = localStore.deviceIdentity.first()?.userId
        _isLoadingDirectory.value = true
        try {
            val users = relayClient.listAccounts().getOrDefault(emptyList())
            _directoryUsers.value = users
                .filter { it.id != myId }
                .sortedBy { it.displayName.lowercase() }
        } finally {
            _isLoadingDirectory.value = false
        }
    }

    suspend fun registerDevice(displayName: String, handle: String) {
        val cleanHandle = handle.trim().lowercase().removePrefix("@")
        val userId = "user-${UUID.randomUUID()}"
        val deviceId = "device-${UUID.randomUUID()}"
        val identity = cryptoEngine.createDeviceIdentity(
            userId = userId,
            deviceId = deviceId,
            displayName = displayName.trim(),
            handle = cleanHandle
        )
        localStore.savePrivateKey(cryptoEngine.exportPrivateKeyPkcs8Base64(userId))
        localStore.saveDeviceIdentity(identity)
        bindRelayAuth(userId)
        // Registro HTTP no relay acontece em background via ensureRegisteredOnRelay()
        // assim que a tela de Conversas abre, sem travar o botão de entrar.
    }

    suspend fun ensureRegisteredOnRelay() {
        var identity = localStore.deviceIdentity.first() ?: return
        val savedKey = localStore.loadPrivateKey()

        // Migração automática caso o aparelho tivesse uma identidade antiga do placeholder (sem chave privada real)
        if (savedKey == null || runCatching { cryptoEngine.importPrivateKey(identity.userId, savedKey) }.isFailure) {
            val upgraded = cryptoEngine.createDeviceIdentity(
                userId = identity.userId,
                deviceId = identity.deviceId,
                displayName = identity.displayName,
                handle = identity.handle
            )
            localStore.savePrivateKey(cryptoEngine.exportPrivateKeyPkcs8Base64(upgraded.userId))
            localStore.saveDeviceIdentity(upgraded)
            identity = upgraded
        }

        bindRelayAuth(identity.userId)
        val user = User(
            id = identity.userId,
            displayName = identity.displayName,
            handle = identity.handle,
            publicKeyFingerprint = identity.publicKeyFingerprint,
            isOnline = true
        )
        val bundle = cryptoEngine.exportPublicKeyBundle(identity)
        relayClient.registerAccount(user, bundle)
    }

    suspend fun createConversation(displayName: String, handle: String): String {
        val cleanHandle = handle.trim().lowercase().removePrefix("@")
        val existing = localStore.conversations.first().firstOrNull {
            it.peer.handle.equals(cleanHandle, ignoreCase = true)
        }
        if (existing != null) return existing.id

        val remote = relayClient.lookupAccount(cleanHandle).getOrNull()
        val peer = remote?.user ?: User(
            id = "peer-$cleanHandle",
            displayName = displayName.trim().ifEmpty { cleanHandle },
            handle = cleanHandle,
            publicKeyFingerprint = "Aguardando registro",
            isOnline = false
        )

        val conversationId = peer.id
        localStore.upsertConversation(
            Conversation(
                id = conversationId,
                peer = peer,
                lastMessagePreview = "",
                lastMessageTimestampMillis = System.currentTimeMillis(),
                isEncrypted = true
            )
        )
        return conversationId
    }

    suspend fun sendMessage(conversationId: String, plaintext: String) {
        val identity = localStore.deviceIdentity.first() ?: return
        val conversation = localStore.conversations.first().firstOrNull { it.id == conversationId } ?: return
        val settings = localStore.settings.first()

        val remotePeer = relayClient.lookupAccount(conversation.peer.handle).getOrNull()
        val effectivePeer = remotePeer?.user ?: conversation.peer
        if (remotePeer != null && effectivePeer.id != conversation.peer.id) {
            localStore.upsertConversation(conversation.copy(peer = effectivePeer))
        }

        val messageId = "env-${UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        val ttlSeconds = settings.disappearingMessagesSeconds
        val localExpiresAt = if (ttlSeconds > 0) now + ttlSeconds * 1_000L else null
        val message = Message(
            id = messageId,
            conversationId = conversationId,
            senderId = identity.userId,
            recipientId = effectivePeer.id,
            body = plaintext,
            timestampMillis = now,
            status = MessageStatus.QUEUED,
            isFromMe = true,
            expiresAtMillis = localExpiresAt
        )
        localStore.saveMessage(message)

        val recipientKey = remotePeer?.keyBundle?.identityPublicKeyBase64.orEmpty()
        if (recipientKey.isBlank()) {
            localStore.updateMessageStatus(messageId, MessageStatus.FAILED)
            return
        }

        // O timer de autodestruição vai DENTRO do texto cifrado E2EE (o servidor não vê!)
        val wirePlaintext = if (ttlSeconds > 0) {
            "__CM_TTL__:$ttlSeconds:$plaintext"
        } else {
            plaintext
        }

        val payload = runCatching {
            cryptoEngine.encrypt(
                senderIdentity = identity,
                recipientPublicKeyBase64 = recipientKey,
                plaintext = wirePlaintext
            )
        }.getOrNull()

        if (payload == null) {
            localStore.updateMessageStatus(messageId, MessageStatus.FAILED)
            return
        }

        val envelope = EncryptedEnvelope(
            envelopeId = messageId,
            conversationId = conversationId,
            senderDeviceId = identity.deviceId,
            senderUserId = identity.userId,
            recipientUserId = effectivePeer.id,
            protocolVersion = payload.protocolVersion,
            ciphertextBase64 = payload.ciphertextBase64,
            createdAtMillis = now,
            expiresAtMillis = now + settings.messageTtlHours * 3_600_000L
        )

        localStore.enqueueOutgoing(envelope)
        val result = relayClient.sendEnvelope(envelope)
        if (result.isSuccess) {
            localStore.removeFromOutgoingQueue(envelope.envelopeId)
            localStore.updateMessageStatus(messageId, MessageStatus.SENT_TO_RELAY)
            // Se malha estiver ligada, também envia direto para entrega offline ultrarrápida
            if (settings.enableNearbyMeshRelay) {
                meshManager?.broadcastEnvelope(envelope, hopCount = 0)
            }
        } else {
            // Sem internet / relay indisponível: tenta entregar pela malha P2P local
            val sentViaMesh = settings.enableNearbyMeshRelay &&
                (meshManager?.broadcastEnvelope(envelope, hopCount = 0) == true)
            if (sentViaMesh) {
                localStore.removeFromOutgoingQueue(envelope.envelopeId)
                localStore.updateMessageStatus(messageId, MessageStatus.SENT_TO_RELAY)
            } else {
                localStore.updateMessageStatus(messageId, MessageStatus.FAILED)
            }
        }
    }

    suspend fun markConversationRead(conversationId: String) {
        val conversation = localStore.conversations.first().firstOrNull { it.id == conversationId } ?: return
        if (conversation.unreadCount != 0) {
            localStore.upsertConversation(conversation.copy(unreadCount = 0))
        }
    }

    suspend fun syncIncomingMessages() {
        val identity = localStore.deviceIdentity.first() ?: return
        val pending = relayClient.fetchPendingEnvelopes(identity.userId).getOrNull().orEmpty()
        if (pending.isEmpty()) return

        val ackIds = mutableListOf<String>()
        for (envelope in pending) {
            processIncomingEnvelope(identity, envelope, viaMesh = false)
            ackIds.add(envelope.envelopeId)
        }

        val settings = localStore.settings.first()
        if (settings.autoDeleteRelayAfterDelivery && ackIds.isNotEmpty()) {
            relayClient.acknowledgeDeliveredFor(identity.userId, ackIds)
        }
    }

    private suspend fun processIncomingEnvelope(
        identity: DeviceIdentity,
        envelope: EncryptedEnvelope,
        viaMesh: Boolean
    ) {
        val senderRemote = relayClient.lookupAccount(envelope.senderUserId).getOrNull()
        val allConversations = localStore.conversations.first()
        val existingByIdOrHandle = allConversations.firstOrNull {
            it.peer.id == envelope.senderUserId ||
                (senderRemote != null && it.peer.handle.equals(senderRemote.user.handle, ignoreCase = true)) ||
                (senderRemote != null && it.id == senderRemote.user.id)
        }
        val senderUser = senderRemote?.user
            ?: existingByIdOrHandle?.peer
            ?: User(
                id = envelope.senderUserId,
                displayName = "Contato",
                handle = envelope.senderUserId.take(10),
                publicKeyFingerprint = "",
                isOnline = true
            )

        val conversationId = existingByIdOrHandle?.id ?: senderUser.id
        if (existingByIdOrHandle == null) {
            localStore.upsertConversation(
                Conversation(
                    id = conversationId,
                    peer = senderUser,
                    lastMessagePreview = "",
                    lastMessageTimestampMillis = envelope.createdAtMillis,
                    isEncrypted = true
                )
            )
        } else if (existingByIdOrHandle.peer.displayName == "Contato" && senderRemote != null) {
            localStore.upsertConversation(existingByIdOrHandle.copy(peer = senderRemote.user))
        }

        val rawDecrypted = runCatching {
            cryptoEngine.decrypt(
                recipientIdentity = identity,
                senderPublicKeyBase64 = senderRemote?.keyBundle?.identityPublicKeyBase64.orEmpty(),
                payload = EncryptedPayload(
                    protocolVersion = envelope.protocolVersion,
                    ciphertextBase64 = envelope.ciphertextBase64
                )
            )
        }.getOrElse { "[Não foi possível decifrar — chave incompatível]" }

        val (decryptedBody, incomingExpiresAt) = parseIncomingTtl(rawDecrypted)

        localStore.saveMessage(
            Message(
                id = envelope.envelopeId,
                conversationId = conversationId,
                senderId = envelope.senderUserId,
                recipientId = identity.userId,
                body = decryptedBody,
                timestampMillis = envelope.createdAtMillis,
                status = MessageStatus.DELIVERED,
                isFromMe = false,
                viaMeshRelay = viaMesh,
                expiresAtMillis = incomingExpiresAt
            )
        )
        if (!isAppInForeground || activeConversationId != conversationId) {
            val notifPreview = when {
                decryptedBody.startsWith("__CM_IMG__:") -> "📷 Enviou uma foto"
                decryptedBody.startsWith("__CM_AUD__:") -> "🎤 Enviou um áudio"
                else -> decryptedBody
            }
            onIncomingMessageNotification?.invoke(
                conversationId,
                senderUser.displayName,
                notifPreview
            )
        }
    }

    suspend fun markMessageDelivered(envelopeId: String) {
        localStore.updateMessageStatus(envelopeId, MessageStatus.DELIVERED)
    }

    suspend fun deleteConversation(conversationId: String) {
        localStore.deleteConversation(conversationId)
    }

    fun purgeExpiredMessages() {
        localStore.purgeExpiredMessages()
    }

    private fun parseIncomingTtl(raw: String): Pair<String, Long?> {
        if (!raw.startsWith("__CM_TTL__:")) return raw to null
        val rest = raw.removePrefix("__CM_TTL__:")
        val sep = rest.indexOf(':')
        if (sep <= 0) return raw to null
        val seconds = rest.substring(0, sep).toIntOrNull() ?: return raw to null
        val body = rest.substring(sep + 1)
        val expiresAt = if (seconds > 0) System.currentTimeMillis() + seconds * 1_000L else null
        return body to expiresAt
    }

    suspend fun updateSettings(transform: (MeshSettings) -> MeshSettings) {
        localStore.updateSettings(transform)
    }

    suspend fun resetIdentity() {
        relayClient.clearAuth()
        localStore.clearDeviceIdentity()
    }
}
