package com.chatmesh.core.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class E2eeCryptoEngineTest {

    @Test
    fun encryptAndDecryptRoundTripWorks() {
        val engine = E2eeCryptoEngine()
        val alice = engine.createDeviceIdentity("alice", "d1", "Alice", "alice")
        val bob = engine.createDeviceIdentity("bob", "d2", "Bob", "bob")

        val secret = "Mensagem secreta ponta a ponta!"
        val encrypted = engine.encrypt(alice, bob.publicKeyBase64, secret)

        assertEquals(E2eeCryptoEngine.PROTOCOL_VERSION_E2EE_V1, encrypted.protocolVersion)
        assertFalse(encrypted.ciphertextBase64.contains("secret"))

        val decrypted = engine.decrypt(bob, alice.publicKeyBase64, encrypted)
        assertEquals(secret, decrypted)
    }

    @Test(expected = CryptoException::class)
    fun wrongRecipientCannotDecrypt() {
        val engine = E2eeCryptoEngine()
        val alice = engine.createDeviceIdentity("alice", "d1", "Alice", "alice")
        val bob = engine.createDeviceIdentity("bob", "d2", "Bob", "bob")
        val eve = engine.createDeviceIdentity("eve", "d3", "Eve", "eve")

        val encrypted = engine.encrypt(alice, bob.publicKeyBase64, "Apenas para Bob")
        engine.decrypt(eve, alice.publicKeyBase64, encrypted)
    }

    @Test(expected = CryptoException::class)
    fun tamperedCiphertextFailsAuthentication() {
        val engine = E2eeCryptoEngine()
        val alice = engine.createDeviceIdentity("alice", "d1", "Alice", "alice")
        val bob = engine.createDeviceIdentity("bob", "d2", "Bob", "bob")

        val encrypted = engine.encrypt(alice, bob.publicKeyBase64, "Integridade garantida")
        val bytes = Base64.getDecoder().decode(encrypted.ciphertextBase64)
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
        val tampered = encrypted.copy(ciphertextBase64 = Base64.getEncoder().encodeToString(bytes))

        engine.decrypt(bob, alice.publicKeyBase64, tampered)
    }

    @Test
    fun exportAndReimportPrivateKeyPreservesDecryption() {
        val engine1 = E2eeCryptoEngine()
        val alice = engine1.createDeviceIdentity("alice", "d1", "Alice", "alice")
        val bob = engine1.createDeviceIdentity("bob", "d2", "Bob", "bob")
        val bobPrivateBackup = engine1.exportPrivateKeyPkcs8Base64(bob.userId)

        val encrypted = engine1.encrypt(alice, bob.publicKeyBase64, "Persistida com chave real")

        val engine2 = E2eeCryptoEngine()
        engine2.importPrivateKey(bob.userId, bobPrivateBackup)
        val decrypted = engine2.decrypt(bob, alice.publicKeyBase64, encrypted)
        assertTrue(decrypted == "Persistida com chave real")
    }
}
