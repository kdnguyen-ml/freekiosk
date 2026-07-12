package com.freekiosk

import android.util.Log
import android.webkit.ClientCertRequest
import android.webkit.WebView
import com.reactnativecommunity.webview.RNCWebViewClient

/**
 * Registers the app-side implementation of the mTLS client-certificate resolver.
 *
 * The [RNCWebViewClient.ClientCertResolver] interface is declared inside react-native-webview
 * (added via patch); the app supplies the behaviour here. Doing it this way preserves the
 * app -> library Gradle dependency direction — the library never references app classes such as
 * [ClientCertStore] (which owns the encrypted keystore and androidx.security dependency).
 *
 * Registered once from [MainApplication.onCreate] so it is in place before any page loads.
 */
object ClientCertResolverImpl {
    private const val TAG = "ClientCertResolver"

    fun register() {
        RNCWebViewClient.clientCertResolver =
            RNCWebViewClient.ClientCertResolver { view: WebView, request: ClientCertRequest ->
                val appContext = view.context.applicationContext
                // Keystore load touches disk + crypto — do it off the UI thread. ClientCertRequest
                // may be answered asynchronously; the WebView keeps the challenge open until then.
                Thread {
                    try {
                        val keyChain = ClientCertStore.loadClientKeyChain(appContext)
                        if (keyChain == null) {
                            // Not configured/enabled — fall back to WebView default handling.
                            request.ignore()
                        } else {
                            request.proceed(keyChain.privateKey, keyChain.chain)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to resolve client certificate: ${e.message}")
                        request.cancel()
                    }
                }.start()
            }
    }
}
