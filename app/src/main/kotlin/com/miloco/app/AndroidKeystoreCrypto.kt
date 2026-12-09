package com.miloco.app

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed `AndroidKeyStore` cryptographic helpers (`docs/architecture.md` §5.2):
 * 1) `AES-256-GCM` master key envelope encryption for at-rest Host `PKCS12` TLS identity & Companion Bearer tokens;
 * 2) User-authentication-bound `ECDSA P-256` (`SHA256withECDSA`) signing key for `BiometricPrompt.CryptoObject`.
 */
object AndroidKeystoreCrypto {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val MASTER_AES_ALIAS = "miloco3_master_aes_gcm_v1"
    private const val BIOMETRIC_EC_ALIAS = "miloco3_biometric_approval_ec_v1"
    private const val SEAL_PREFIX = "aks1:"

    fun sealString(plaintext: String): String = runCatching {
        val key = getOrCreateMasterAesKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ivB64 = Base64.getEncoder().encodeToString(cipher.iv)
        val ctB64 = Base64.getEncoder().encodeToString(cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8)))
        "$SEAL_PREFIX$ivB64:$ctB64"
    }.getOrDefault(plaintext)

    fun unsealString(stored: String): String {
        if (!stored.startsWith(SEAL_PREFIX)) return stored
        val body = stored.removePrefix(SEAL_PREFIX)
        val sep = body.indexOf(':')
        require(sep > 0) { "Malformed AndroidKeyStore sealed envelope" }
        val iv = Base64.getDecoder().decode(body.substring(0, sep))
        val ct = Base64.getDecoder().decode(body.substring(sep + 1))
        val key = getOrCreateMasterAesKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), StandardCharsets.UTF_8)
    }

    /**
     * Generates (or returns) a biometric-gated ECDSA P-256 public key SPKI Base64 in `AndroidKeyStore`.
     * Returns `null` if the device has no enrolled strong biometric screen lock yet.
     */
    fun getOrCreateBiometricApprovalPublicKeySpkiBase64(): String? = runCatching {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!ks.containsAlias(BIOMETRIC_EC_ALIAS)) {
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                BIOMETRIC_EC_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(true)
                .build()
            kpg.initialize(spec)
            kpg.generateKeyPair()
        }
        val cert = ks.getCertificate(BIOMETRIC_EC_ALIAS) ?: return@runCatching null
        Base64.getEncoder().encodeToString(cert.publicKey.encoded)
    }.getOrNull()

    fun initHardwareBiometricSignature(): Signature? = runCatching {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val privKey = ks.getKey(BIOMETRIC_EC_ALIAS, null) as? PrivateKey ?: return@runCatching null
        Signature.getInstance("SHA256withECDSA").apply {
            initSign(privKey)
        }
    }.getOrNull()

    private fun getOrCreateMasterAesKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(MASTER_AES_ALIAS, null) as? SecretKey)?.let { return it }

        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            MASTER_AES_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        kg.init(spec)
        return kg.generateKey()
    }
}
