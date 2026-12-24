package io.github.mhe1239.baton

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

private const val KEY_ALIAS = "baton-tokens"
private const val IV_BYTES = 12

/** 상태는 JSON으로, 토큰은 Keystore 키로 암호화해 SharedPreferences에 둔다. */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("baton", Context.MODE_PRIVATE)
    private var savedTokens: Map<String, String>? = null

    fun load(): SavedState {
        // 키가 사라졌거나 값이 깨졌으면 토큰만 비우고 다시 입력받는다
        val tokens = runCatching {
            val o = JSONObject(decrypt(prefs.getString("tokens", null)!!))
            o.keys().asSequence().associateWith { o.getString(it) }
        }.getOrDefault(emptyMap())
        val state = savedStateFrom(prefs.getString("state", "")!!, tokens)
        savedTokens = state.pcs.associate { it.name to it.token } // 토큰을 바꾸지 않은 저장이 암호문을 덮어쓰지 않게
        return state
    }

    fun save(s: SavedState) {
        val tokens = s.pcs.associate { it.name to it.token }
        prefs.edit {
            putString("state", s.toJson())
            if (tokens != savedTokens) putString("tokens", encrypt(JSONObject(tokens).toString()))
        }
        savedTokens = tokens
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
        }.generateKey()
    }

    private fun encrypt(text: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(text.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(data: String): String {
        val raw = Base64.decode(data, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, IV_BYTES))
        return c.doFinal(raw, IV_BYTES, raw.size - IV_BYTES).decodeToString()
    }
}
