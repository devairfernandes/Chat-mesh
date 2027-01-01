package com.chatmesh.app

import android.content.Context
import android.content.SharedPreferences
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Implementação persistente em SharedPreferences + JSON (zero dependências extras)
 * para manter login, conversas, mensagens, fila offline e configurações ao fechar o app.
 *
 * Em produção, migrar para Room + SQLCipher + Android Keystore.
 */
class SharedPreferencesLocalStore(context: Context) : LocalStore {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val queueMutex = Mutex()
    private val outgoingQueue = mutableListOf<EncryptedEnvelope>()

    private val _deviceIdentity = MutableStateFlow(loadIdentity())
    override val deviceIdentity: Flow<DeviceIdentity?> = _deviceIdentity.asStateFlow()

    val currentIdentitySnapshot: DeviceIdentity?
        get() = _deviceIdentity.value

    private val _conversations = MutableStateFlow(loadConversations())
    override val conversations: Flow<List<Conversation>> = _conversations.asStateFlow()

    private val _messagesByConversation = MutableStateFlow(loadMessages())

    private val _settings = MutableStateFlow(loadSettings())
    override val settings: Flow<MeshSettings> = _settings.asStateFlow()

    init {
        outgoingQueue.addAll(loadOutgoingQueue())
    }

    override fun observeMessages(conversationId: String): Flow<List<Message>> =
        _messagesByConversation.map { map ->
            map[conversationId].orEmpty().sortedBy { it.timestampMillis }
        }

    override suspend fun saveDeviceIdentity(identity: DeviceIdentity) {
        _deviceIdentity.value = identity
        val json = JSONObject().apply {
            put("userId", identity.userId)
            put("deviceId", identity.deviceId)
            put("displayName", identity.displayName)
            put("handle", identity.handle)
            put("publicKeyBase64", identity.publicKeyBase64)
            put("publicKeyFingerprint", identity.publicKeyFingerprint)
            put("createdAtMillis", identity.createdAtMillis)
        }
        prefs.edit().putString(KEY_IDENTITY, json.toString()).apply()
    }

    override suspend fun clearDeviceIdentity() {
        _deviceIdentity.value = null
        _conversations.value = emptyList()
        _messagesByConversation.value = emptyMap()
        queueMutex.withLock { outgoingQueue.clear() }
        prefs.edit()
            .remove(KEY_IDENTITY)
            .remove(KEY_PRIVATE_KEY)
            .remove(KEY_CONVERSATIONS)
            .remove(KEY_MESSAGES)
            .remove(KEY_OUTGOING_QUEUE)
            .apply()
    }

    fun savePrivateKey(privateKeyPkcs8Base64: String) {
        val protectedValue = runCatching { KeystoreVault.encrypt(privateKeyPkcs8Base64) }
            .getOrDefault(privateKeyPkcs8Base64)
        prefs.edit().putString(KEY_PRIVATE_KEY, protectedValue).apply()
    }

    fun loadPrivateKey(): String? {
        val raw = prefs.getString(KEY_PRIVATE_KEY, null)?.takeIf { it.isNotBlank() } ?: return null
        val decrypted = KeystoreVault.decrypt(raw) ?: return null
        // Migração transparente: se estava salvo sem Android Keystore, recifra agora
        if (!KeystoreVault.isEncrypted(raw)) {
            savePrivateKey(decrypted)
        }
        return decrypted
    }

    override suspend fun upsertConversation(conversation: Conversation) {
        val updated = _conversations.updateAndGetList { current ->
            val filtered = current.filterNot { it.id == conversation.id }
            (filtered + conversation).sortedByDescending { it.lastMessageTimestampMillis }
        }
        persistConversations(updated)
    }

    suspend fun deleteConversation(conversationId: String) {
        val updatedConvos = _conversations.updateAndGetList { list ->
            list.filterNot { it.id == conversationId }
        }
        persistConversations(updatedConvos)

        val updatedMessages = _messagesByConversation.updateAndGetMap { current ->
            current - conversationId
        }
        persistMessages(updatedMessages)
    }

    override suspend fun saveMessage(message: Message) {
        val updatedMessages = _messagesByConversation.updateAndGetMap { current ->
            val existing = current[message.conversationId].orEmpty().filterNot { it.id == message.id }
            current + (message.conversationId to (existing + message))
        }
        persistMessages(updatedMessages)

        val updatedConversations = _conversations.updateAndGetList { list ->
            list.map { convo ->
                if (convo.id == message.conversationId) {
                    convo.copy(
                        lastMessagePreview = formatConversationPreview(message.body),
                        lastMessageTimestampMillis = message.timestampMillis,
                        unreadCount = if (message.isFromMe) 0 else convo.unreadCount + 1
                    )
                } else {
                    convo
                }
            }.sortedByDescending { it.lastMessageTimestampMillis }
        }
        persistConversations(updatedConversations)
    }

    override suspend fun updateMessageStatus(messageId: String, status: MessageStatus) {
        val updatedMessages = _messagesByConversation.updateAndGetMap { current ->
            current.mapValues { (_, messages) ->
                messages.map { msg ->
                    if (msg.id == messageId) msg.copy(status = status) else msg
                }
            }
        }
        persistMessages(updatedMessages)
    }

    override suspend fun enqueueOutgoing(envelope: EncryptedEnvelope) =
        queueMutex.withLock {
            outgoingQueue.add(envelope)
            persistOutgoingQueue(outgoingQueue)
        }

    override suspend fun getOutgoingQueue(): List<EncryptedEnvelope> =
        queueMutex.withLock { outgoingQueue.toList() }

    override suspend fun removeFromOutgoingQueue(envelopeId: String) =
        queueMutex.withLock {
            outgoingQueue.removeAll { it.envelopeId == envelopeId }
            persistOutgoingQueue(outgoingQueue)
        }

    override suspend fun updateSettings(transform: (MeshSettings) -> MeshSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        persistSettings(next)
    }

    private fun loadIdentity(): DeviceIdentity? {
        val raw = prefs.getString(KEY_IDENTITY, null) ?: return null
        return runCatching {
            val json = JSONObject(raw)
            DeviceIdentity(
                userId = json.getString("userId"),
                deviceId = json.getString("deviceId"),
                displayName = json.getString("displayName"),
                handle = json.getString("handle"),
                publicKeyBase64 = json.getString("publicKeyBase64"),
                publicKeyFingerprint = json.getString("publicKeyFingerprint"),
                createdAtMillis = json.getLong("createdAtMillis")
            )
        }.getOrNull()
    }

    private fun loadConversations(): List<Conversation> {
        val raw = prefs.getString(KEY_CONVERSATIONS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val peerObj = obj.getJSONObject("peer")
                    add(
                        Conversation(
                            id = obj.getString("id"),
                            peer = User(
                                id = peerObj.getString("id"),
                                displayName = peerObj.getString("displayName"),
                                handle = peerObj.getString("handle"),
                                publicKeyFingerprint = peerObj.getString("publicKeyFingerprint"),
                                isOnline = peerObj.optBoolean("isOnline", false)
                            ),
                            lastMessagePreview = obj.optString("lastMessagePreview", ""),
                            lastMessageTimestampMillis = obj.optLong("lastMessageTimestampMillis", 0L),
                            unreadCount = obj.optInt("unreadCount", 0),
                            isEncrypted = obj.optBoolean("isEncrypted", true)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun persistConversations(list: List<Conversation>) {
        val arr = JSONArray()
        list.forEach { convo ->
            val peerObj = JSONObject().apply {
                put("id", convo.peer.id)
                put("displayName", convo.peer.displayName)
                put("handle", convo.peer.handle)
                put("publicKeyFingerprint", convo.peer.publicKeyFingerprint)
                put("isOnline", convo.peer.isOnline)
            }
            val obj = JSONObject().apply {
                put("id", convo.id)
                put("peer", peerObj)
                put("lastMessagePreview", convo.lastMessagePreview)
                put("lastMessageTimestampMillis", convo.lastMessageTimestampMillis)
                put("unreadCount", convo.unreadCount)
                put("isEncrypted", convo.isEncrypted)
            }
            arr.put(obj)
        }
        prefs.edit().putString(KEY_CONVERSATIONS, arr.toString()).apply()
    }

    private fun loadMessages(): Map<String, List<Message>> {
        val raw = prefs.getString(KEY_MESSAGES, null) ?: return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            val result = mutableMapOf<String, List<Message>>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val convId = keys.next()
                val arr = root.getJSONArray(convId)
                val list = buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        val status = runCatching {
                            MessageStatus.valueOf(obj.optString("status", MessageStatus.DELIVERED.name))
                        }.getOrDefault(MessageStatus.DELIVERED)
                        add(
                            Message(
                                id = obj.getString("id"),
                                conversationId = obj.getString("conversationId"),
                                senderId = obj.getString("senderId"),
                                recipientId = obj.getString("recipientId"),
                                body = obj.getString("body"),
                                timestampMillis = obj.getLong("timestampMillis"),
                                status = status,
                                isFromMe = obj.optBoolean("isFromMe", false),
                                viaMeshRelay = obj.optBoolean("viaMeshRelay", false),
                                expiresAtMillis = if (obj.has("expiresAtMillis") && !obj.isNull("expiresAtMillis")) {
                                    obj.getLong("expiresAtMillis")
                                } else {
                                    null
                                }
                            )
                        )
                    }
                }
                result[convId] = list
            }
            result
        }.getOrDefault(emptyMap())
    }

    private fun persistMessages(map: Map<String, List<Message>>) {
        val root = JSONObject()
        map.forEach { (convId, messages) ->
            val arr = JSONArray()
            messages.forEach { msg ->
                val obj = JSONObject().apply {
                    put("id", msg.id)
                    put("conversationId", msg.conversationId)
                    put("senderId", msg.senderId)
                    put("recipientId", msg.recipientId)
                    put("body", msg.body)
                    put("timestampMillis", msg.timestampMillis)
                    put("status", msg.status.name)
                    put("isFromMe", msg.isFromMe)
                    put("viaMeshRelay", msg.viaMeshRelay)
                    if (msg.expiresAtMillis != null) {
                        put("expiresAtMillis", msg.expiresAtMillis)
                    }
                }
                arr.put(obj)
            }
            root.put(convId, arr)
        }
        prefs.edit().putString(KEY_MESSAGES, root.toString()).apply()
    }

    private fun loadOutgoingQueue(): List<EncryptedEnvelope> {
        val raw = prefs.getString(KEY_OUTGOING_QUEUE, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        EncryptedEnvelope(
                            envelopeId = obj.getString("envelopeId"),
                            conversationId = obj.getString("conversationId"),
                            senderDeviceId = obj.getString("senderDeviceId"),
                            senderUserId = obj.getString("senderUserId"),
                            recipientUserId = obj.getString("recipientUserId"),
                            protocolVersion = obj.getInt("protocolVersion"),
                            ciphertextBase64 = obj.getString("ciphertextBase64"),
                            createdAtMillis = obj.getLong("createdAtMillis"),
                            expiresAtMillis = obj.getLong("expiresAtMillis")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun persistOutgoingQueue(list: List<EncryptedEnvelope>) {
        val arr = JSONArray()
        list.forEach { env ->
            arr.put(
                JSONObject().apply {
                    put("envelopeId", env.envelopeId)
                    put("conversationId", env.conversationId)
                    put("senderDeviceId", env.senderDeviceId)
                    put("senderUserId", env.senderUserId)
                    put("recipientUserId", env.recipientUserId)
                    put("protocolVersion", env.protocolVersion)
                    put("ciphertextBase64", env.ciphertextBase64)
                    put("createdAtMillis", env.createdAtMillis)
                    put("expiresAtMillis", env.expiresAtMillis)
                }
            )
        }
        prefs.edit().putString(KEY_OUTGOING_QUEUE, arr.toString()).apply()
    }

    fun purgeExpiredMessages(nowMillis: Long = System.currentTimeMillis()): Int {
        var removedCount = 0
        val updatedMap = _messagesByConversation.updateAndGetMap { current ->
            current.mapValues { (_, messages) ->
                val kept = messages.filter { msg ->
                    val exp = msg.expiresAtMillis
                    val expired = exp != null && exp <= nowMillis
                    if (expired) removedCount++
                    !expired
                }
                kept
            }
        }
        if (removedCount > 0) {
            persistMessages(updatedMap)
            val updatedConvos = _conversations.updateAndGetList { list ->
                list.map { convo ->
                    val latest = updatedMap[convo.id].orEmpty().maxByOrNull { it.timestampMillis }
                    convo.copy(
                        lastMessagePreview = latest?.body?.let(::formatConversationPreview).orEmpty(),
                        lastMessageTimestampMillis = latest?.timestampMillis ?: convo.lastMessageTimestampMillis
                    )
                }
            }
            persistConversations(updatedConvos)
        }
        return removedCount
    }

    private fun loadSettings(): MeshSettings {
        val raw = prefs.getString(KEY_SETTINGS, null) ?: return MeshSettings()
        return runCatching {
            val obj = JSONObject(raw)
            MeshSettings(
                autoDeleteRelayAfterDelivery = obj.optBoolean("autoDeleteRelayAfterDelivery", true),
                showReadReceipts = obj.optBoolean("showReadReceipts", false),
                allowMobileDataForRelay = obj.optBoolean("allowMobileDataForRelay", false),
                restrictOnLowBattery = obj.optBoolean("restrictOnLowBattery", true),
                enableNearbyMeshRelay = obj.optBoolean("enableNearbyMeshRelay", false),
                maxHopCount = obj.optInt("maxHopCount", 2),
                messageTtlHours = obj.optInt("messageTtlHours", 24),
                disappearingMessagesSeconds = obj.optInt("disappearingMessagesSeconds", 0)
            )
        }.getOrDefault(MeshSettings())
    }

    private fun persistSettings(settings: MeshSettings) {
        val obj = JSONObject().apply {
            put("autoDeleteRelayAfterDelivery", settings.autoDeleteRelayAfterDelivery)
            put("showReadReceipts", settings.showReadReceipts)
            put("allowMobileDataForRelay", settings.allowMobileDataForRelay)
            put("restrictOnLowBattery", settings.restrictOnLowBattery)
            put("enableNearbyMeshRelay", settings.enableNearbyMeshRelay)
            put("maxHopCount", settings.maxHopCount)
            put("messageTtlHours", settings.messageTtlHours)
            put("disappearingMessagesSeconds", settings.disappearingMessagesSeconds)
        }
        prefs.edit().putString(KEY_SETTINGS, obj.toString()).apply()
    }

    private fun MutableStateFlow<List<Conversation>>.updateAndGetList(
        transform: (List<Conversation>) -> List<Conversation>
    ): List<Conversation> {
        var latest: List<Conversation> = emptyList()
        update {
            latest = transform(it)
            latest
        }
        return latest
    }

    private fun MutableStateFlow<Map<String, List<Message>>>.updateAndGetMap(
        transform: (Map<String, List<Message>>) -> Map<String, List<Message>>
    ): Map<String, List<Message>> {
        var latest: Map<String, List<Message>> = emptyMap()
        update {
            latest = transform(it)
            latest
        }
        return latest
    }

    private fun formatConversationPreview(body: String): String = when {
        body.startsWith("__CM_IMG__:") -> "📷 Foto"
        body.startsWith("__CM_AUD__:") -> "🎤 Mensagem de voz"
        else -> body
    }

    companion object {
        private const val PREFS_NAME = "chatmesh_local_store"
        private const val KEY_IDENTITY = "device_identity"
        private const val KEY_PRIVATE_KEY = "device_private_key_pkcs8"
        private const val KEY_CONVERSATIONS = "conversations"
        private const val KEY_MESSAGES = "messages"
        private const val KEY_OUTGOING_QUEUE = "outgoing_queue"
        private const val KEY_SETTINGS = "settings"
    }
}
