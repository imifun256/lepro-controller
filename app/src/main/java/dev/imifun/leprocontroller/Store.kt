package dev.imifun.leprocontroller

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Credentials encrypted with an AndroidKeyStore AES-GCM key, stored in
 *  app-private SharedPreferences. Animations stored as plain JSON. */
object Store {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("lepro", Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry("lepro_store", null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder("lepro_store",
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }

    fun saveCredentials(ctx: Context, account: String, password: String, region: String?) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val plain = JSONObject().put("account", account).put("password", password)
            .put("region", region ?: "").toString().toByteArray()
        val enc = cipher.doFinal(plain)
        prefs(ctx).edit()
            .putString("cred_iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("cred", Base64.encodeToString(enc, Base64.NO_WRAP)).apply()
    }

    fun loadCredentials(ctx: Context): Triple<String, String, String?>? {
        val p = prefs(ctx)
        val iv = p.getString("cred_iv", null) ?: return null
        val enc = p.getString("cred", null) ?: return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, key(),
                    GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP))) }
            val o = JSONObject(String(cipher.doFinal(Base64.decode(enc, Base64.NO_WRAP))))
            Triple(o.getString("account"), o.getString("password"),
                o.optString("region").ifEmpty { null })
        } catch (e: Exception) { null }
    }

    fun clearCredentials(ctx: Context) {
        prefs(ctx).edit().remove("cred").remove("cred_iv").apply()
    }

    fun saveAnimations(ctx: Context, anims: List<Animation>) {
        val arr = JSONArray(); anims.forEach { arr.put(it.toJson()) }
        prefs(ctx).edit().putString("animations", arr.toString()).apply()
    }

    fun loadAnimations(ctx: Context): MutableList<Animation> {
        val text = prefs(ctx).getString("animations", null) ?: return mutableListOf()
        val arr = try { JSONArray(text) } catch (e: Exception) { return mutableListOf() }
        return (0 until arr.length()).map { Animation.fromJson(arr.getJSONObject(it)) }
            .toMutableList()
    }
}
