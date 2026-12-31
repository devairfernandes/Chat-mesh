package com.chatmesh.core.model

/**
 * Representa um usuário do ChatMesh.
 * Em produção, a identidade pública é vinculada à chave de identidade do dispositivo.
 */
data class User(
    val id: String,
    val displayName: String,
    val handle: String,
    val publicKeyFingerprint: String,
    val isOnline: Boolean = false
)

/**
 * Identidade local do dispositivo atual.
 * As chaves privadas nunca deixam o aparelho.
 */
data class DeviceIdentity(
    val userId: String,
    val deviceId: String,
    val displayName: String,
    val handle: String,
    val publicKeyBase64: String,
    val publicKeyFingerprint: String,
    val createdAtMillis: Long
)

/**
 * Resumo de conversa individual (1:1) exibido na lista de conversas.
 */
data class Conversation(
    val id: String,
    val peer: User,
    val lastMessagePreview: String = "",
    val lastMessageTimestampMillis: Long = 0L,
    val unreadCount: Int = 0,
    val isEncrypted: Boolean = true
)

enum class MessageStatus {
    QUEUED,
    SENT_TO_RELAY,
    DELIVERED,
    FAILED
}

/**
 * Mensagem já decifrada apenas em memória/armazenamento local seguro no dispositivo.
 */
data class Message(
    val id: String,
    val conversationId: String,
    val senderId: String,
    val recipientId: String,
    val body: String,
    val timestampMillis: Long,
    val status: MessageStatus = MessageStatus.QUEUED,
    val isFromMe: Boolean = false,
    val viaMeshRelay: Boolean = false,
    val expiresAtMillis: Long? = null
)

/**
 * Envelope opaco trafegado pelo servidor de entrega temporária (ou futuros nós P2P).
 * O servidor NÃO possui chaves para ler [ciphertextBase64].
 */
data class EncryptedEnvelope(
    val envelopeId: String,
    val conversationId: String,
    val senderDeviceId: String,
    val senderUserId: String,
    val recipientUserId: String,
    val protocolVersion: Int,
    val ciphertextBase64: String,
    val createdAtMillis: Long,
    val expiresAtMillis: Long
)

/**
 * Preferências de privacidade, rede, bateria e futuro encaminhamento P2P.
 */
data class MeshSettings(
    val autoDeleteRelayAfterDelivery: Boolean = true,
    val showReadReceipts: Boolean = false,
    val allowMobileDataForRelay: Boolean = false,
    val restrictOnLowBattery: Boolean = true,
    val enableNearbyMeshRelay: Boolean = false, // Fase 3: desabilitado por padrão
    val maxHopCount: Int = 2,
    val messageTtlHours: Int = 24,
    val disappearingMessagesSeconds: Int = 0 // 0 = desligado
)
