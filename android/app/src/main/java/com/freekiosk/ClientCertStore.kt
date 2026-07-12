package com.freekiosk

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate

/**
 * ClientCertStore — secure at-rest store for the mTLS client certificate.
 *
 * Holds the operator-imported PKCS#12 (.p12) bytes + password so the forked WebView can
 * answer `onReceivedClientCertRequest` silently (no OS chooser), the way Fully Kiosk Browser
 * does. This is DISTINCT from [CertificateModule] / the upstream self-signed SSL-trust code,
 * which handles SERVER trust (`onReceivedSslError`) — this handles the CLIENT certificate.
 *
 * Why a native store (not JS Keychain): the client-cert challenge is answered inside
 * react-native-webview's Java `RNCWebViewClient.onReceivedClientCertRequest`, which needs the
 * key + chain natively at request time. Both this module and that patched callback read here.
 *
 * Cert material is stored in EncryptedSharedPreferences (Android Keystore-backed). The .p12 is
 * itself password-protected; the password is the sensitive part and never leaves the device.
 */
object ClientCertStore {

    private const val PREFS_FILE = "freekiosk_client_cert"
    private const val KEY_P12_BASE64 = "p12_base64"
    private const val KEY_PASSWORD = "p12_password"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_ALIAS = "alias"
    private const val TAG = "ClientCertStore"

    /** Loaded client identity ready to hand to [android.webkit.ClientCertRequest.proceed]. */
    data class ClientKeyChain(
        val privateKey: PrivateKey,
        val chain: Array<X509Certificate>,
    )

    /** Human-readable status for the settings screen. */
    data class Status(
        val hasCert: Boolean,
        val enabled: Boolean,
        val subject: String?,
        val issuer: String?,
        val notAfterEpochMs: Long,
    )

    private fun prefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context.applicationContext,
            PREFS_FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    /**
     * Validate and persist a PKCS#12 bundle. Loading the keystore with the supplied password
     * both verifies the password is correct and confirms the bundle contains a usable key entry.
     * Throws on wrong password / malformed bundle / no key entry so the caller can surface it.
     */
    fun store(context: Context, p12Base64: String, password: String) {
        val bytes = Base64.decode(p12Base64, Base64.DEFAULT)
        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(ByteArrayInputStream(bytes), password.toCharArray())
        val alias = firstKeyAlias(keyStore)
            ?: throw IllegalArgumentException("PKCS#12 bundle contains no private-key entry")
        // Confirm the key is actually retrievable with this password.
        keyStore.getKey(alias, password.toCharArray()) as? PrivateKey
            ?: throw IllegalArgumentException("PKCS#12 entry is not a private key")

        prefs(context).edit()
            .putString(KEY_P12_BASE64, p12Base64)
            .putString(KEY_PASSWORD, password)
            .putString(KEY_ALIAS, alias)
            .putBoolean(KEY_ENABLED, true)
            .apply()
    }

    fun hasCert(context: Context): Boolean =
        !prefs(context).getString(KEY_P12_BASE64, null).isNullOrEmpty()

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false) && hasCert(context)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    /**
     * Load the client identity for a TLS handshake. Returns null when disabled or unconfigured
     * (caller should then let the WebView fall back to its default challenge handling).
     */
    fun loadClientKeyChain(context: Context): ClientKeyChain? {
        if (!isEnabled(context)) return null
        val p = prefs(context)
        val p12Base64 = p.getString(KEY_P12_BASE64, null) ?: return null
        val password = p.getString(KEY_PASSWORD, null) ?: return null

        val bytes = Base64.decode(p12Base64, Base64.DEFAULT)
        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(ByteArrayInputStream(bytes), password.toCharArray())
        val alias = p.getString(KEY_ALIAS, null) ?: firstKeyAlias(keyStore) ?: return null

        val privateKey = keyStore.getKey(alias, password.toCharArray()) as? PrivateKey ?: return null
        val chain = keyStore.getCertificateChain(alias)
            ?.mapNotNull { it as? X509Certificate }
            ?.toTypedArray()
            ?: return null
        if (chain.isEmpty()) return null
        return ClientKeyChain(privateKey, chain)
    }

    fun status(context: Context): Status {
        val enabled = isEnabled(context)
        val has = hasCert(context)
        if (!has) return Status(hasCert = false, enabled = false, subject = null, issuer = null, notAfterEpochMs = 0L)
        val leaf = runCatching { loadForInspection(context) }.getOrNull()
        return Status(
            hasCert = true,
            enabled = enabled,
            subject = leaf?.subjectDN?.name,
            issuer = leaf?.issuerDN?.name,
            notAfterEpochMs = leaf?.notAfter?.time ?: 0L,
        )
    }

    private fun loadForInspection(context: Context): X509Certificate? {
        val p = prefs(context)
        val p12Base64 = p.getString(KEY_P12_BASE64, null) ?: return null
        val password = p.getString(KEY_PASSWORD, null) ?: return null
        val bytes = Base64.decode(p12Base64, Base64.DEFAULT)
        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(ByteArrayInputStream(bytes), password.toCharArray())
        val alias = p.getString(KEY_ALIAS, null) ?: firstKeyAlias(keyStore) ?: return null
        return keyStore.getCertificate(alias) as? X509Certificate
    }

    private fun firstKeyAlias(keyStore: KeyStore): String? {
        val aliases = keyStore.aliases()
        while (aliases.hasMoreElements()) {
            val alias = aliases.nextElement()
            if (keyStore.isKeyEntry(alias)) return alias
        }
        return null
    }
}
