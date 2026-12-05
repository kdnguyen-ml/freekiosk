# Silent printing (IPP) + mTLS client certificate

This fork adds two capabilities for running a locked-down kiosk against a mutual-TLS-gated site (e.g. `example.com`) and printing from it with **zero human interaction — no dialogs**:

1. **mTLS client certificate** — the WebView answers a TLS client-certificate challenge silently from an operator-imported `.p12`, so the site loads with no OS certificate-picker.
2. **Silent IPP printing** — a page inside the WebView submits a PDF straight to a network printer over IPP (IPP Everywhere), never touching Android's `PrintManager` / print dialog.

Both are **additive** and sit alongside the upstream features they resemble:

| Upstream (unchanged) | This fork adds |
|---|---|
| `PrintModule` — Android `PrintManager`, **shows a dialog** | `IppPrintModule` — driverless IPP, **no dialog** |
| `CertificateModule` — trusts self-signed **server** certs (`onReceivedSslError`) | `ClientCertModule` — presents a **client** cert (`onReceivedClientCertRequest`) |

---

## 1. mTLS client certificate

### Operator setup
Settings → **Security** → **Client Certificate (mTLS)**:
1. Enter the `.p12` password.
2. Tap **Import .p12…** and pick the certificate file (the original `cert.p12`, not one already installed into the Android system keystore — those generally can't be exported back out).
3. Toggle **Use for mutual TLS** on.

The certificate bytes + password are stored **encrypted on the device** (EncryptedSharedPreferences, `ClientCertStore`) and never leave it.

### How it works
- The react-native-webview patch adds `onReceivedClientCertRequest` plus a small `ClientCertResolver` interface **inside the library**. The app registers the implementation (`ClientCertResolverImpl`, wired from `MainApplication.onCreate`) — this keeps the app → library Gradle dependency direction intact (the library never references app classes).
- The resolver reads the stored identity from `ClientCertStore` off the UI thread and calls `request.proceed(privateKey, chain)` — no chooser. When no cert is configured/enabled it calls `request.ignore()` so default behaviour applies.
- WebView caches the response per host:port for the app's lifetime, so the callback fires roughly once per run.

### Server trust — nothing to configure (for production)
A production host serving a **Let's Encrypt** certificate (e.g. via Caddy automatic HTTPS) is already trusted by Android's WebView. A private CA, if one is used, is needed only **server-side** to verify client certs. No `network_security_config` / bundled CA is needed.

> ⚠️ This holds only for the production host. If a device is ever pointed at a local/staging host whose **server** cert is signed by the private CA (e.g. `localhost:8443`, `Caddyfile.local-mtls`), that host's WebView would need explicit server-CA trust — out of scope here.

### Compatibility note
Some Android devices reject `.p12` bundles encrypted with AES256-SHA256. If import/handshake fails on a specific device, re-export the `.p12` with TripleDES-SHA1 (per Fully Kiosk's guidance).

---

## 2. Silent IPP printing

### Operator setup
Settings → **General** → **Silent Printing (IPP)**:
1. Enable silent printing.
2. Enter the **printer address** (IP or hostname), **port** (default `631`), and **copies**.
3. Tap **Test Print** to send a small generated test page and confirm reachability + that the printer accepts `application/pdf`.

### The bridge contract (page ⇄ WebView)

**Feature detection** — a page detects it is running inside this fork via:
```js
if (window.__FREEKIOSK_SILENT_PRINT__) { /* bridge available */ }
```

**Request** — page → native (`window.ReactNativeWebView.postMessage`, string only):
```js
window.ReactNativeWebView.postMessage(JSON.stringify({
  type: 'silentPrint',
  id: 'unique-id',        // echoed back in the result
  pdfBase64: '<base64>',   // the PDF bytes (page already holds the blob)
  filename: 'Quote-123.pdf',
  copies: 1                // optional; falls back to the device setting
}));
```

**Response** — native → page (a `fk-print-result` event on `window`):
```js
window.addEventListener('fk-print-result', (e) => {
  const { id, ok, error } = e.data; // error is null on success
});
```

`error` is one of:

| Code | Meaning | Safe for the page to retry? |
|---|---|---|
| `NO_PRINTER` | Silent printing disabled or no address configured | No — no wait will configure a printer |
| `BAD_PDF` | Missing / undecodable PDF bytes | No — the same bytes will fail again |
| `PRINTER_UNREACHABLE` | Could not connect to the printer (host/timeout) | **Yes** — raised before any job is submitted |
| `PRINT_FAILED` | Printer was reached, but the job failed once submitted | No — a job may still be in flight |
| `IPP_ERROR` | Printer reachable but advertises no format we can send | No |

Only `PRINTER_UNREACHABLE` is retryable, and that is a contract rather than a description. `submit()` is split into two phases: connecting and reading capabilities (where an asleep printer fails, before a job exists) rejects with `PRINTER_UNREACHABLE`, while everything from `printJob` onward rejects with `PRINT_FAILED`. Reporting a post-submit failure as `PRINTER_UNREACHABLE` would make the page re-post a job the printer may still be printing, putting a second physical copy in the tray. If you add an error path, put it on the correct side of that line. `submit()` is shared by both the silent-print bridge and the settings **Test Print** button, so both surface these same two-phase codes.

`IppConfig.timeout` is pinned to 15s (gmuth applies it to both connect and read, and defaults to 30s). The page waits 45s before declaring an ack lost, so the native side is guaranteed to fail first and return a code the page can act on, rather than the two timers racing.

On failure the device also shows a brief toast. **A print dialog is never opened** — unsuitable for an unattended kiosk. The page owns any fallback.

### Converting a blob to base64 (page side)
```js
const toBase64 = (blob) => new Promise((resolve, reject) => {
  const r = new FileReader();
  r.onload = () => resolve(String(r.result).split(',')[1]); // strip data: prefix
  r.onerror = reject;
  r.readAsDataURL(blob);
});
```

### Integrating a web app (separate, later work)
If your page already fetches a document as a blob for printing (e.g. via a hidden iframe and `.print()`), the follow-up change is: if `window.__FREEKIOSK_SILENT_PRINT__`, base64-encode that blob and post the `silentPrint` message (awaiting `fk-print-result`) instead. See the design choice below for why this bridge is used instead of a loopback REST call.

---

## Implementation notes

- **IPP library:** gmuth `de.gmuth:ipp-client:3.5.1` (MIT, zero third-party deps). Submits `IppPrinter(URI("ipp://<addr>:<port>/ipp/print")).printJob(stream, DocumentFormat.PDF, copies(n))` off the main thread.
- **EncryptedSharedPreferences:** `androidx.security:security-crypto:1.1.0-alpha06` — the de-facto standard release (the library has been in alpha for years; it is more stable than the deprecated `MasterKeys` API in 1.0.0).
- **The react-native-webview patch** (`patches/react-native-webview+13.16.0.patch`) adds `onReceivedClientCertRequest` plus the `ClientCertResolver` interface. Verified applying cleanly via `npm ci` → patch-package (`react-native-webview@13.16.0 ✔`).
- **gmuth API actually used** (verified against the 3.5.1 jar): `IppPrinter(URI).printJob(InputStream, DocumentFormat.PDF, TemplateAttributes.copies(n))`; printer state is `printer.state`; supported formats are `printer.documentFormatSupported`. Note `DocumentFormat.PWG_RASTER` also exists — that is the fallback if the printer turns out not to accept `application/pdf`.

### Design choice: bridge vs. loopback REST
A loopback REST trigger (`http://127.0.0.1/api/print`) was considered as an alternative mechanism. This fork uses the **in-page postMessage bridge** instead, because in an Android WebView the HTTP server binds all LAN interfaces, its body parser is JSON-only (binary PDF is net-new work), and the bridge needs no bound port at all (an https→http-localhost fetch is also blocked without `MIXED_CONTENT_ALWAYS_ALLOW`).

---

## Build & verification

```bash
cp android/gradle.properties.template android/gradle.properties  # REQUIRED — gitignored, absent on a fresh clone
npm ci                                   # installs deps + applies patches (postinstall: patch-package)
npm run typecheck                        # tsc --noEmit
npm run lint
cd android && ./gradlew assembleRelease
```

Status of this feature branch: `patch-package` applies ✔, `tsc --noEmit` 0 errors ✔, `:app:compileReleaseKotlin` BUILD SUCCESSFUL ✔. (`npm test` fails on a **pre-existing** issue — the RN template `__tests__/App.test.tsx` cannot transform `@react-navigation/native`'s ESM; it is unrelated to this feature.)

> Without the `gradle.properties` copy, Gradle fails with *"contains AndroidX dependencies, but the `android.useAndroidX` property is not enabled"*. The template also sets the 4 GB build heap.

### Document format — RESOLVED (this was the design's biggest risk)

IPP Everywhere only *mandates* PWG-Raster/JPEG; `application/pdf` is printer-specific. Tested against the real **Brother DCP-T780DW** (192.168.50.176):

```
document-format-supported = image/urf, image/pwg-raster, image/jpeg,
                            application/octet-stream, application/vnd.brother-hbp
```

**No `application/pdf`.** Measured behaviour, per format:

| Sent as | IPP response | Actually prints? |
|---|---|---|
| `application/pdf` | `client-error-document-format-not-supported` | ❌ rejected outright |
| `application/octet-stream` | **`successful-ok`** | ❌ **NO — silently discarded** (no page; `queued-job-count` stays 0; printer never leaves `idle`) |
| `image/jpeg` | `successful-ok` | ✅ **yes** — printer goes to `state=processing`, page comes out |

> ⚠️ **`application/octet-stream` is a trap.** It reports success and throws the job away. Never "fix" a format problem by falling back to it — always confirm the printer actually enters `processing` / a page appears.

So `submit()` does:
- printer advertises `application/pdf` → send the PDF as-is
- else printer advertises `image/jpeg` → **rasterize the PDF on-device** with Android's built-in `PdfRenderer` (200 dpi, white-filled canvas — PdfRenderer leaves untouched areas transparent, which would otherwise turn black in JPEG) and submit `image/jpeg`, one job per page
- else → fail with a clear error

No extra dependency (PdfRenderer is in the Android framework). Multi-page PDFs become one IPP job per page; for a 1–2 page quote/invoice this is fine.
