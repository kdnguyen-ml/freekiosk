package com.freekiosk

import android.app.Activity
import android.content.Intent
import android.util.Base64
import com.facebook.react.bridge.ActivityEventListener
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.WritableMap

/**
 * ClientCertModule — JS bridge for managing the mTLS client certificate (.p12) used by the
 * WebView to authenticate to mTLS-gated sites (e.g. acomfence.shop) with no OS chooser dialog.
 *
 * Persistence + the actual TLS-handshake use live in [ClientCertStore], which the patched
 * react-native-webview `onReceivedClientCertRequest` reads directly at request time.
 *
 * Distinct from [CertificateModule] (upstream, server self-signed SSL-trust). Kept separate so
 * upstream FreeKiosk remains mergeable.
 */
class ClientCertModule(reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext), ActivityEventListener {

    private var pendingPromise: Promise? = null
    private var pendingPassword: String = ""

    init {
        reactContext.addActivityEventListener(this)
    }

    override fun getName(): String = NAME

    /**
     * Open a document picker for a .p12/.pfx file and import it with [password]. Resolves with the
     * new status, or rejects with a friendly error (wrong password / malformed / cancelled).
     */
    @ReactMethod
    fun pickAndImportP12(password: String, promise: Promise) {
        val activity = reactApplicationContext.currentActivity
        if (activity == null) {
            promise.reject("NO_ACTIVITY", "No activity available to open the file picker")
            return
        }
        if (pendingPromise != null) {
            promise.reject("BUSY", "A certificate import is already in progress")
            return
        }
        pendingPromise = promise
        pendingPassword = password
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(
                    Intent.EXTRA_MIME_TYPES,
                    arrayOf("application/x-pkcs12", "application/pkcs12", "application/octet-stream"),
                )
            }
            activity.startActivityForResult(intent, PICK_P12_REQUEST)
        } catch (e: Exception) {
            pendingPromise = null
            pendingPassword = ""
            promise.reject("PICKER_ERROR", e.message, e)
        }
    }

    /** Import a base64-encoded .p12 directly (used by tests / programmatic callers). */
    @ReactMethod
    fun importP12(p12Base64: String, password: String, promise: Promise) {
        Thread { storeAndResolve(p12Base64, password, promise) }.start()
    }

    @ReactMethod
    fun getStatus(promise: Promise) {
        try {
            promise.resolve(buildStatus())
        } catch (e: Exception) {
            promise.reject("STATUS_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun setEnabled(enabled: Boolean, promise: Promise) {
        try {
            ClientCertStore.setEnabled(reactApplicationContext, enabled)
            promise.resolve(buildStatus())
        } catch (e: Exception) {
            promise.reject("SET_ENABLED_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun clearClientCert(promise: Promise) {
        try {
            ClientCertStore.clear(reactApplicationContext)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("CLEAR_ERROR", e.message, e)
        }
    }

    override fun onActivityResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != PICK_P12_REQUEST) return
        val promise = pendingPromise ?: return
        val password = pendingPassword
        pendingPromise = null
        pendingPassword = ""

        if (resultCode != Activity.RESULT_OK || data?.data == null) {
            promise.reject("CANCELLED", "No file selected")
            return
        }
        val uri = data.data ?: return
        Thread {
            try {
                val bytes = reactApplicationContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalArgumentException("Could not read the selected file")
                val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                storeAndResolve(base64, password, promise)
            } catch (e: Exception) {
                DebugLog.errorProduction(NAME, "Failed to read/import client certificate: ${e.message}")
                promise.reject("IMPORT_FAILED", friendlyError(e), e)
            }
        }.start()
    }

    override fun onNewIntent(intent: Intent) {
        // Not used.
    }

    private fun storeAndResolve(p12Base64: String, password: String, promise: Promise) {
        try {
            ClientCertStore.store(reactApplicationContext, p12Base64, password)
            promise.resolve(buildStatus())
        } catch (e: Exception) {
            DebugLog.errorProduction(NAME, "Failed to import client certificate: ${e.message}")
            promise.reject("IMPORT_FAILED", friendlyError(e), e)
        }
    }

    private fun buildStatus(): WritableMap {
        val status = ClientCertStore.status(reactApplicationContext)
        return Arguments.createMap().apply {
            putBoolean("hasCert", status.hasCert)
            putBoolean("enabled", status.enabled)
            putString("subject", status.subject)
            putString("issuer", status.issuer)
            putDouble("notAfter", status.notAfterEpochMs.toDouble())
        }
    }

    private fun friendlyError(e: Exception): String {
        val msg = e.message ?: ""
        return when {
            msg.contains("password", ignoreCase = true) ||
                msg.contains("mac", ignoreCase = true) ||
                msg.contains("integrity", ignoreCase = true) ->
                "Wrong password, or the .p12 file is not valid."
            msg.contains("no private-key", ignoreCase = true) ->
                "That file has no private key — export a .p12 that includes the key."
            else -> "Could not import certificate: $msg"
        }
    }

    companion object {
        const val NAME = "ClientCertModule"
        private const val PICK_P12_REQUEST = 9101
    }
}
