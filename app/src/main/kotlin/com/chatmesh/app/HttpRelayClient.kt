package com.chatmesh.app

import com.chatmesh.core.crypto.KeyBundle
import com.chatmesh.core.model.EncryptedEnvelope
import com.chatmesh.core.model.User
import com.chatmesh.core.network.RelayClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class RemoteAccount(
    val user: User,
    val keyBundle: KeyBundle
)

/**
 * Cliente HTTP real do relay do ChatMesh (zero dependências extras — usa HttpURLConnection + org.json).
 * Padrão: https://relay.sentineldns.net
 */
class HttpRelayClient(
    private val baseUrl: String = DEFAULT_RELAY_URL
) : RelayClient {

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
                val (code, resp) = request("POST", "/v1/accounts", body.toString())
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
                val (code, resp) = request("GET", "/v1/accounts", null)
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
                val (code, resp) = request("GET", "/v1/accounts/$encoded", null)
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
                val (code, resp) = request("POST", "/v1/delivery/envelopes", body.toString())
                if (code !in 200..299) {
                    error("Falha ao enviar envelope (HTTP $code): $resp")
                }
            }
        }

    override suspend fun fetchPendingEnvelopes(recipientUserId: String): Result<List<EncryptedEnvelope>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val encoded = URLEncoder.encode(recipientUserId, "UTF-8")
                val (code, resp) = request("GET", "/v1/delivery/envelopes?recipientId=$encoded", null)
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
                                protocolVersion = obj.optInt("protocolVersion", 0),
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
            val (code, resp) = request("POST", "/v1/delivery/ack", body.toString())
            if (code !in 200..299) {
                error("Falha ao confirmar ACK (HTTP $code): $resp")
            }
        }
    }

    private fun request(method: String, path: String, jsonBody: String?): Pair<Int, String> {
        val url = URL(baseUrl.trimEnd('/') + path)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8_000
            readTimeout = 10_000
            setRequestProperty("Accept", "application/json")
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        return try {
            if (jsonBody != null) {
                conn.outputStream.use { out ->
                    out.write(jsonBody.toByteArray(Charsets.UTF_8))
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
