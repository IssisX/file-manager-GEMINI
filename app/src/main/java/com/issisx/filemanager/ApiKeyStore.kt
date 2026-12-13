package com.issisx.filemanager

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Stores only AES-GCM ciphertext in private preferences; key material stays in Android Keystore. */
class ApiKeyStore(context:Context) {
    private val prefs=context.getSharedPreferences("anthropic_key",Context.MODE_PRIVATE)
    private val alias="file_manager_anthropic_v1"
    private fun key(create:Boolean):SecretKey {
        val store=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing=store.getKey(alias,null)
        if(existing is SecretKey) return existing
        require(create) { "Saved API key is unavailable; enter it again" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    fun configured()=prefs.contains("cipher")
    fun save(value:String) {
        require(value.isNotBlank() && value.length<=512)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key(true))
        val sealed=cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        check(prefs.edit().putString("iv",Base64.encodeToString(cipher.iv,Base64.NO_WRAP))
            .putString("cipher",Base64.encodeToString(sealed,Base64.NO_WRAP)).commit()) { "Could not save key" }
    }
    fun read():String? {
        val sealed=prefs.getString("cipher",null) ?: return null
        val iv=prefs.getString("iv",null) ?: error("Saved API key is incomplete")
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,Base64.decode(iv,Base64.NO_WRAP)))
        return cipher.doFinal(Base64.decode(sealed,Base64.NO_WRAP)).toString(Charsets.UTF_8)
    }
    fun clear() { check(prefs.edit().clear().commit()) }
}
