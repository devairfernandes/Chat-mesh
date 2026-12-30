package com.chatmesh.backend.accounts

/**
 * Contratos de referência para o serviço de contas e diretório de chaves públicas.
 *
 * Regra de segurança:
 * Este serviço armazena apenas metadados mínimos e chaves PÚBLICAS (PreKeyBundles).
 * Chaves privadas nunca são enviadas ao servidor.
 */
data class RegisterAccountRequest(
    val userId: String,
    val deviceId: String,
    val displayName: String,
    val handle: String,
    val identityPublicKeyBase64: String,
    val signedPreKeyBase64: String,
    val signatureBase64: String,
    val oneTimePreKeysBase64: List<String> = emptyList()
)

data class PublicKeyBundleResponse(
    val userId: String,
    val deviceId: String,
    val identityPublicKeyBase64: String,
    val signedPreKeyBase64: String,
    val signatureBase64: String,
    val oneTimePreKeyBase64: String?
)

interface AccountsService {
    suspend fun registerAccount(request: RegisterAccountRequest)
    suspend fun lookupByHandle(handle: String): PublicKeyBundleResponse?
    suspend fun getKeyBundle(userId: String): PublicKeyBundleResponse?
    suspend fun replenishOneTimePreKeys(userId: String, deviceId: String, preKeysBase64: List<String>)
}
