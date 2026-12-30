package com.chatmesh.app

import com.chatmesh.core.crypto.CryptoEngine
import com.chatmesh.core.crypto.EncryptedPayload
import com.chatmesh.core.crypto.PlaceholderCryptoEngine
import com.chatmesh.core.model.Conversation
import com.chatmesh.core.model.DeviceIdentity
import com.chatmesh.core.model.EncryptedEnvelope
import com.chatmesh.core.model.MeshSettings
import com.chatmesh.core.model.Message
import com.chatmesh.core.model.MessageStatus
import com.chatmesh.core.model.User
import com.chatmesh.core.storage.LocalStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import java.util.UUID

/**
 * Container manual simples de dependências conectado ao relay real
 * em https://relay.sentineldns.net.
 */
class AppContainer(
    val cryptoEngine: CryptoEngine = PlaceholderCryptoEngine(),
    val relayClient: HttpRelayClient = HttpRelayClient(),
    val localStore: LocalStore
) {
    val deviceIdentity: Flow<DeviceIdentity?> = localStore.deviceIdentity
    val conversations: Flow<List<Conversation>> = localStore.conversations
    val settings: Flow<MeshSettings> = localStore.settings

    private val _directoryUsers = MutableStateFlow<List<User>>(emptyList())
    val directoryUsers: Flow<List<User>> = _directoryUsers.asStateFlow()

    private val _isLoadingDirectory = MutableStateFlow(false)
    val isLoadingDirectory: Flow<Boolean> = _isLoadingDirectory.asStateFlow()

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
        localStore.saveDeviceIdentity(identity)

        val user = User(
            id = userId,
            displayName = identity.displayName,
            handle = cleanHandle,
            publicKeyFingerprint = identity.publicKeyFingerprint,
            isOnline = true
        )
        val bundle = cryptoEngine.exportPublicKeyBundle(identity)
        relayClient.registerAccount(user, bundle)
    }

    suspend fun ensureRegisteredOnRelay() {
        val identity = localStore.deviceIdentity.first() ?: return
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

        // Se o contato ainda não estava resolvido no relay, tenta buscar agora pelo @handle
        val remotePeer = relayClient.lookupAccount(conversation.peer.handle).getOrNull()
        val effectivePeer = remotePeer?.user ?: conversation.peer
        if (remotePeer != null && effectivePeer.id != conversation.peer.id) {
            localStore.upsertConversation(conversation.copy(peer = effectivePeer))
        }

        val messageId = "msg-${UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        val message = Message(
            id = messageId,
            conversationId = conversationId,
            senderId = identity.userId,
            recipientId = effectivePeer.id,
            body = plaintext,
            timestampMillis = now,
            status = MessageStatus.QUEUED,
            isFromMe = true
        )
        localStore.saveMessage(message)

        val recipientKey = remotePeer?.keyBundle?.identityPublicKeyBase64.orEmpty()
        val payload = cryptoEngine.encrypt(
            senderIdentity = identity,
            recipientPublicKeyBase64 = recipientKey,
            plaintext = plaintext
        )

        val envelope = EncryptedEnvelope(
            envelopeId = "env-${UUID.randomUUID()}",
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
        } else {
            localStore.updateMessageStatus(messageId, MessageStatus.FAILED)
        }
    }

    suspend fun syncIncomingMessages() {
        val identity = localStore.deviceIdentity.first() ?: return
        val pending = relayClient.fetchPendingEnvelopes(identity.userId).getOrNull().orEmpty()
        if (pending.isEmpty()) return

        val ackIds = mutableListOf<String>()
        for (envelope in pending) {
            val senderRemote = relayClient.lookupAccount(envelope.senderUserId).getOrNull()
            val senderUser = senderRemote?.user ?: User(
                id = envelope.senderUserId,
                displayName = "Contato",
                handle = envelope.senderUserId.take(10),
                publicKeyFingerprint = "",
                isOnline = true
            )

            val localConversation = localStore.conversations.first().firstOrNull {
                it.peer.id == senderUser.id || it.peer.handle.equals(senderUser.handle, ignoreCase = true)
            }
            val conversationId = localConversation?.id ?: senderUser.id
            if (localConversation == null) {
                localStore.upsertConversation(
                    Conversation(
                        id = conversationId,
                        peer = senderUser,
                        lastMessagePreview = "",
                        lastMessageTimestampMillis = envelope.createdAtMillis,
                        isEncrypted = true
                    )
                )
            }

            val decryptedBody = runCatching {
                cryptoEngine.decrypt(
                    recipientIdentity = identity,
                    senderPublicKeyBase64 = senderRemote?.keyBundle?.identityPublicKeyBase64.orEmpty(),
                    payload = EncryptedPayload(
                        protocolVersion = envelope.protocolVersion,
                        ciphertextBase64 = envelope.ciphertextBase64
                    )
                )
            }.getOrElse { "[Não foi possível decifrar]" }

            localStore.saveMessage(
                Message(
                    id = envelope.envelopeId,
                    conversationId = conversationId,
                    senderId = envelope.senderUserId,
                    recipientId = identity.userId,
                    body = decryptedBody,
                    timestampMillis = envelope.createdAtMillis,
                    status = MessageStatus.DELIVERED,
                    isFromMe = false
                )
            )
            ackIds.add(envelope.envelopeId)
        }

        val settings = localStore.settings.first()
        if (settings.autoDeleteRelayAfterDelivery && ackIds.isNotEmpty()) {
            relayClient.acknowledgeDeliveredFor(identity.userId, ackIds)
        }
    }

    suspend fun updateSettings(transform: (MeshSettings) -> MeshSettings) {
        localStore.updateSettings(transform)
    }

    suspend fun resetIdentity() {
        localStore.clearDeviceIdentity()
    }
}
