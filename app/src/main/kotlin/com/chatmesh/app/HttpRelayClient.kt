package com.chatmesh.app

import com.chatmesh.core.crypto.KeyBundle
import com.chatmesh.core.model.EncryptedEnvelope
import com.chatmesh.core.model.User
import com.chatmesh.core.network.RelayClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class RemoteAccount(
    val user: User,
    val keyBundle: KeyBundle
)

typealias RequestSigner = (method: String, pathWithoutQuery: String, timestampMillis: Long, bodyUtf8: String) -> String

/**
 * Cliente HTTP autenticado do relay ChatMesh (ECDSA P-256 + SSE em tempo real).
 * Zero dependências externas (usa HttpURLConnection + org.json).
 */
class HttpRelayClient(
    private val baseUrl: String = DEFAULT_RELAY_URL
) : RelayClient {

    @Volatile
    private var authUserId: String? = null

    @Volatile
    private var requestSigner: RequestSigner? = null

    fun configureAuth(userId: String, signer: RequestSigner) {
        authUserId = userId
        requestSigner = signer
    }

    fun clearAuth() {
        authUserId = null
        requestSigner = null
    }

    override suspend fun registerAccount(user: User, keyBundle: KeyBundle): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = JSONObject().apply {
                    put("userId", user.id)
                    put("deviceId", keyBundle.deviceId)
                    put("displayName", user.displayName)
                    put("handle", user.handle)
                    put("publicKeyFingerprint", user.publicKeyFingerprint)
                    put("identityPublicKeyBase64", keyBundle.identityPublicKeyBase64)
                    put("signedPreKeyBase64", keyBundle.signedPreKeyBase64)
                    put("signatureBase64", keyBundle.signatureBase64)
                    if (keyBundle.oneTimePreKeyBase64 != null) {
                        put("oneTimePreKeyBase64", keyBundle.oneTimePreKeyBase64)
                    }
                }
                val (code, resp) = request("POST", "/v1/accounts", null, body.toString(), authenticated = false)
                if (code !in 200..299) {
                    error("Falha ao registrar conta (HTTP $code): $resp")
                }
            }
        }

    override suspend fun fetchPublicKeyBundle(userId: String): Result<KeyBundle?> =
        lookupAccount(userId).map { it?.keyBundle }

    suspend fun listAccounts(): Result<List<User>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val (code, resp) = request("GET", "/v1/accounts", null, null, authenticated = false)
                if (code !in 200..299) {
                    error("Falha ao listar contas (HTTP $code): $resp")
                }
                val root = JSONObject(resp)
                val arr = root.optJSONArray("accounts") ?: JSONArray()
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        add(
                            User(
                                id = obj.getString("userId"),
                                displayName = obj.getString("displayName"),
                                handle = obj.getString("handle"),
                                publicKeyFingerprint = obj.optString("publicKeyFingerprint", ""),
                                isOnline = true
                            )
                        )
                    }
                }
            }
        }

    suspend fun lookupAccount(idOrHandle: String): Result<RemoteAccount?> =
        withContext(Dispatchers.IO) {
            runCatching {
                val encoded = URLEncoder.encode(idOrHandle.trim().removePrefix("@"), "UTF-8")
                val (code, resp) = request("GET", "/v1/accounts/$encoded", null, null, authenticated = false)
                if (code == 404) return@runCatching null
                if (code !in 200..299) {
                    error("Falha ao consultar conta (HTTP $code): $resp")
                }
                val json = JSONObject(resp)
                val user = User(
                    id = json.getString("userId"),
                    displayName = json.getString("displayName"),
                    handle = json.getString("handle"),
                    publicKeyFingerprint = json.optString("publicKeyFingerprint", ""),
                    isOnline = true
                )
                val bundle = KeyBundle(
                    userId = json.getString("userId"),
                    deviceId = json.getString("deviceId"),
                    identityPublicKeyBase64 = json.getString("identityPublicKeyBase64"),
                    signedPreKeyBase64 = json.optString("signedPreKeyBase64", ""),
                    signatureBase64 = json.optString("signatureBase64", ""),
                    oneTimePreKeyBase64 = json.optString("oneTimePreKeyBase64").takeIf { it.isNotEmpty() && it != "null" }
                )
                RemoteAccount(user = user, keyBundle = bundle)
            }
        }

    override suspend fun sendEnvelope(envelope: EncryptedEnvelope): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = JSONObject().apply {
                    put("envelopeId", envelope.envelopeId)
                    put("conversationId", envelope.conversationId)
                    put("senderDeviceId", envelope.senderDeviceId)
                    put("senderUserId", envelope.senderUserId)
                    put("recipientUserId", envelope.recipientUserId)
                    put("protocolVersion", envelope.protocolVersion)
                    put("ciphertextBase64", envelope.ciphertextBase64)
                    put("createdAtMillis", envelope.createdAtMillis)
                    put("expiresAtMillis", envelope.expiresAtMillis)
                }
                val (code, resp) = request("POST", "/v1/delivery/envelopes", null, body.toString(), authenticated = true)
                if (code !in 200..299) {
                    error("Falha ao enviar envelope (HTTP $code): $resp")
                }
            }
        }

    override suspend fun fetchPendingEnvelopes(recipientUserId: String): Result<List<EncryptedEnvelope>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val encoded = URLEncoder.encode(recipientUserId, "UTF-8")
                val (code, resp) = request(
                    method = "GET",
                    pathWithoutQuery = "/v1/delivery/envelopes",
                    query = "recipientId=$encoded",
                    jsonBody = null,
                    authenticated = true
                )
                if (code !in 200..299) {
                    error("Falha ao buscar envelopes (HTTP $code): $resp")
                }
                val root = JSONObject(resp)
                val arr = root.optJSONArray("envelopes") ?: JSONArray()
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        add(
                            EncryptedEnvelope(
                                envelopeId = obj.getString("envelopeId"),
                                conversationId = obj.optString("conversationId", ""),
                                senderDeviceId = obj.optString("senderDeviceId", ""),
                                senderUserId = obj.getString("senderUserId"),
                                recipientUserId = obj.getString("recipientUserId"),
                                protocolVersion = obj.optInt("protocolVersion", 1),
                                ciphertextBase64 = obj.getString("ciphertextBase64"),
                                createdAtMillis = obj.optLong("createdAtMillis", 0L),
                                expiresAtMillis = obj.optLong("expiresAtMillis", 0L)
                            )
                        )
                    }
                }
            }
        }

    override suspend fun acknowledgeDelivered(envelopeIds: List<String>): Result<Unit> =
        acknowledgeDeliveredFor(recipientUserId = null, envelopeIds = envelopeIds)

    suspend fun acknowledgeDeliveredFor(
        recipientUserId: String?,
        envelopeIds: List<String>
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (envelopeIds.isEmpty()) return@withContext Result.success(Unit)
        runCatching {
            val body = JSONObject().apply {
                if (recipientUserId != null) put("recipientUserId", recipientUserId)
                put("envelopeIds", JSONArray(envelopeIds))
            }
            val (code, resp) = request("POST", "/v1/delivery/ack", null, body.toString(), authenticated = true)
            if (code !in 200..299) {
                error("Falha ao confirmar ACK (HTTP $code): $resp")
            }
        }
    }

    /**
     * Escuta eventos SSE (Server-Sent Events) autenticados em tempo real (<200ms).
     * Reconecta automaticamente caso a conexão caia.
     */
    suspend fun observeIncomingEvents(
        recipientUserId: String,
        onEnvelopeAvailable: suspend () -> Unit,
        onDeliveryReceipt: suspend (envelopeId: String) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(recipientUserId, "UTF-8")
        val path = "/v1/delivery/stream"
        val url = URL("${baseUrl.trimEnd('/')}$path?recipientId=$encoded")
        while (currentCoroutineContext().isActive) {
            var conn: HttpURLConnection? = null
            try {
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8_000
                    readTimeout = 45_000
                    setRequestProperty("Accept", "text/event-stream")
                    setRequestProperty("Cache-Control", "no-cache")
                    applyAuthHeaders(this, "GET", path, "")
                }
                if (conn.responseCode in 200..299) {
                    BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                        var currentEvent = ""
                        while (currentCoroutineContext().isActive) {
                            val line = reader.readLine() ?: break
                            when {
                                line.startsWith("event:") -> currentEvent = line.removePrefix("event:").trim()
                                line.startsWith("data:") -> {
                                    val data = line.removePrefix("data:").trim()
                                    if (currentEvent == "envelope" || currentEvent == "ready") {
                                        onEnvelopeAvailable()
                                    } else if (currentEvent == "receipt") {
                                        val envId = runCatching {
                                            JSONObject(data).optString("envelopeId", "")
                                        }.getOrDefault("")
                                        if (envId.isNotEmpty()) {
                                            onDeliveryReceipt(envId)
                                        }
                                    }
                                }
                                line.isBlank() -> currentEvent = ""
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Silencioso: reconecta após breve espera
            } finally {
                conn?.disconnect()
            }
            delay(2_000L)
        }
    }

    private fun applyAuthHeaders(
        conn: HttpURLConnection,
        method: String,
        pathWithoutQuery: String,
        bodyUtf8: String
    ) {
        val userId = authUserId ?: return
        val signer = requestSigner ?: return
        val ts = System.currentTimeMillis()
        val sig = runCatching { signer(method, pathWithoutQuery, ts, bodyUtf8) }.getOrNull() ?: return
        conn.setRequestProperty("X-ChatMesh-User-Id", userId)
        conn.setRequestProperty("X-ChatMesh-Timestamp", ts.toString())
        conn.setRequestProperty("X-ChatMesh-Signature", sig)
    }

    private fun request(
        method: String,
        pathWithoutQuery: String,
        query: String?,
        jsonBody: String?,
        authenticated: Boolean
    ): Pair<Int, String> {
        val fullPath = if (query.isNullOrBlank()) pathWithoutQuery else "$pathWithoutQuery?$query"
        val url = URL(baseUrl.trimEnd('/') + fullPath)
        val bodyStr = jsonBody.orEmpty()
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 4_000
            readTimeout = 5_000
            setRequestProperty("Accept", "application/json")
            if (authenticated) {
                applyAuthHeaders(this, method, pathWithoutQuery, bodyStr)
            }
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        return try {
            if (jsonBody != null) {
                conn.outputStream.use { out ->
                    out.write(bodyStr.toByteArray(Charsets.UTF_8))
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to text
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val DEFAULT_RELAY_URL = "https://relay.sentineldns.net"
    }
}
