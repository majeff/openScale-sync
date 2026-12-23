package com.health.openscale.sync.core.source

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class XiaomiSession(
    val serviceToken: String,
    val passToken: String,
    val refreshToken: String? = null,
    val expiresAtEpochMs: Long? = null,
    val region: String
)

interface TokenVault {
    fun read(sourceId: String): XiaomiSession?
    fun write(sourceId: String, session: XiaomiSession)
    fun clear(sourceId: String)
}

class AndroidKeystoreTokenVault private constructor(
    private val preferences: SharedPreferences
) : TokenVault {
    override fun read(sourceId: String): XiaomiSession? {
        val payload = preferences.getString("$sourceId.payload", null) ?: return null
        val fields = runCatching { decrypt(payload).split('\u001f', limit = 6) }.getOrNull()
            ?: return null
        if (fields.size < 5) return null
        return XiaomiSession(
            serviceToken = fields[0],
            passToken = fields[1],
            refreshToken = fields[2].ifEmpty { null },
            expiresAtEpochMs = fields[3].toLongOrNull(),
            region = fields[4]
        )
    }

    override fun write(sourceId: String, session: XiaomiSession) {
        val value = listOf(
            session.serviceToken,
            session.passToken,
            session.refreshToken.orEmpty(),
            session.expiresAtEpochMs?.toString().orEmpty(),
            session.region
        ).joinToString("\u001f")
        preferences.edit().putString("$sourceId.payload", encrypt(value)).apply()
    }

    override fun clear(sourceId: String) {
        preferences.edit().remove("$sourceId.payload").apply()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.getEncoder().encodeToString(cipher.iv)
        val cipherText = Base64.getEncoder().encodeToString(
            cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        )
        return "$iv\u001e$cipherText"
    }

    private fun decrypt(value: String): String {
        val (encodedIv, encodedCipherText) = value.split('\u001e', limit = 2)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(GCM_TAG_BITS, Base64.getDecoder().decode(encodedIv))
        )
        return cipher.doFinal(Base64.getDecoder().decode(encodedCipherText)).toString(Charsets.UTF_8)
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "openScaleSyncCloudToken"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val PREFERENCES_FILE = "openScaleSyncSecureTokens"

        fun create(context: Context) = AndroidKeystoreTokenVault(
            context.applicationContext.getSharedPreferences(PREFERENCES_FILE, Context.MODE_PRIVATE)
        )
    }
}
