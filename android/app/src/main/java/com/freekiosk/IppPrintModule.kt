package com.freekiosk

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Base64
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import de.gmuth.ipp.attributes.DocumentFormat
import de.gmuth.ipp.attributes.TemplateAttributes.copies
import de.gmuth.ipp.client.IppConfig
import de.gmuth.ipp.client.IppPrinter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.time.Duration

/**
 * IppPrintModule — silent, driverless printing via IPP (IPP Everywhere).
 *
 * Submits `application/pdf` directly to a network printer (e.g. Brother DCP-T780DW) at
 * ipp://<address>:<port>/ipp/print using the gmuth ipp-client library. This NEVER goes through
 * Android's PrintManager / print dialog — it is the unattended-kiosk path.
 *
 * Distinct from the upstream [PrintModule], which uses Android's print framework (shows a dialog)
 * and is left untouched for non-kiosk sites and upstream mergeability.
 *
 * All network work runs off the main thread. Errors are returned to JS with coded reasons
 * (PRINTER_UNREACHABLE / IPP_ERROR / BAD_PDF) so the WebView bridge can ack the page + toast.
 */
class IppPrintModule(reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    override fun getName(): String = NAME

    /**
     * Submit a base64-encoded PDF to the printer.
     * @param pdfBase64 the PDF bytes, base64-encoded (the page already holds the blob)
     */
    @ReactMethod
    fun printPdf(pdfBase64: String, address: String, port: Int, numCopies: Int, promise: Promise) {
        Thread {
            val bytes = try {
                Base64.decode(pdfBase64, Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                promise.reject("BAD_PDF", "Could not decode PDF data", e)
                return@Thread
            }
            if (bytes.isEmpty()) {
                promise.reject("BAD_PDF", "Empty PDF data")
                return@Thread
            }
            submit(bytes, address, port, numCopies.coerceAtLeast(1), promise)
        }.start()
    }

    /**
     * Probe the printer's IPP attributes. Used to verify the device advertises
     * `application/pdf` in document-format-supported (the Phase-0 gate) and for the
     * settings "Test Print" reachability check.
     */
    @ReactMethod
    fun probePrinter(address: String, port: Int, promise: Promise) {
        Thread {
            try {
                val printer = IppPrinter(uriFor(address, port), ippConfig = IppConfig(timeout = IPP_TIMEOUT))
                val formats = runCatching { printer.documentFormatSupported }.getOrDefault(emptyList())
                val pdfAdvertised = formats.any { it.equals(MIME_PDF, ignoreCase = true) }
                val jpegAdvertised = formats.any { it.equals(MIME_JPEG, ignoreCase = true) }
                val result = Arguments.createMap().apply {
                    putString("name", runCatching { printer.name.toString() }.getOrNull())
                    putString("state", runCatching { printer.state.toString() }.getOrNull())
                    putBoolean("pdfSupported", pdfAdvertised)
                    // The format we will actually submit under (see submit()).
                    putString(
                        "willUseFormat",
                        when {
                            pdfAdvertised -> MIME_PDF
                            jpegAdvertised -> "$MIME_JPEG (PDF rasterized on-device)"
                            else -> "unsupported"
                        },
                    )
                    putArray("documentFormatSupported", Arguments.createArray().apply {
                        formats.forEach { pushString(it) }
                    })
                }
                promise.resolve(result)
            } catch (e: Exception) {
                promise.reject(reachabilityCode(e), e.message ?: "Printer probe failed", e)
            }
        }.start()
    }

    /**
     * Print a small, natively-generated one-page test PDF. Confirms end-to-end that the printer
     * accepts our application/pdf submission and physically prints.
     */
    @ReactMethod
    fun printTestPage(address: String, port: Int, promise: Promise) {
        Thread {
            val bytes = try {
                buildTestPdf()
            } catch (e: Exception) {
                promise.reject("IPP_ERROR", "Failed to build test page: ${e.message}", e)
                return@Thread
            }
            submit(bytes, address, port, 1, promise)
        }.start()
    }

    /**
     * Submit a PDF, choosing a document-format the printer genuinely supports.
     *
     * IPP Everywhere only *mandates* PWG-Raster/JPEG — `application/pdf` is printer-specific.
     * Verified against a Brother DCP-T780DW (document-format-supported = image/urf,
     * image/pwg-raster, image/jpeg, application/octet-stream, application/vnd.brother-hbp):
     *  - `application/pdf`          → rejected: client-error-document-format-not-supported
     *  - `application/octet-stream` → returns successful-ok but the job is SILENTLY DISCARDED
     *                                 (no page, queued-job-count stays 0). A trap — never use it.
     *  - `image/jpeg`               → really prints (printer goes to state=processing).
     *
     * So: send the PDF as-is only when the printer actually advertises application/pdf; otherwise
     * rasterize it on-device (Android's built-in PdfRenderer) and send image/jpeg, one job per page.
     */
    private fun submit(bytes: ByteArray, address: String, port: Int, numCopies: Int, promise: Promise) {
        if (address.isBlank()) {
            promise.reject("NO_PRINTER", "Printer address is not configured")
            return
        }
        // Phase 1 — connect and read capabilities. IppPrinter fetches printer attributes on
        // construction, so this is where an asleep or absent printer fails, and it fails
        // before any job exists. Reported separately from phase 2 precisely so the page can
        // tell "nothing was submitted, safe to retry" from "a job may already be printing".
        val printer = try {
            IppPrinter(uriFor(address, port), ippConfig = IppConfig(timeout = IPP_TIMEOUT))
        } catch (e: Exception) {
            DebugLog.errorProduction(NAME, "IPP printer unreachable: ${e.message}")
            promise.reject(reachabilityCode(e), e.message ?: "Printer unreachable", e)
            return
        }
        // Reads the attributes already fetched during construction — no further network I/O.
        val supported = runCatching { printer.documentFormatSupported }.getOrDefault(emptyList())

        // Phase 2 — submit. Any failure past this point may leave a job in flight, so it must
        // never be reported with a retryable code: re-posting would put a second copy in the
        // tray. See useEstimatePrinter.js → RETRYABLE_PRINT_ERRORS.
        try {
            val supportsPdf = supported.any { it.equals(MIME_PDF, ignoreCase = true) }
            val supportsJpeg = supported.any { it.equals(MIME_JPEG, ignoreCase = true) }
            DebugLog.d(NAME, "Printer formats=$supported (pdf=$supportsPdf jpeg=$supportsJpeg)")

            val jobId: Int = when {
                supportsPdf -> {
                    val job = printer.printJob(
                        ByteArrayInputStream(bytes), DocumentFormat.PDF, copies(numCopies),
                    )
                    runCatching { job.id }.getOrDefault(-1)
                }

                supportsJpeg -> {
                    val pages = renderPdfToJpegPages(bytes)
                    if (pages.isEmpty()) {
                        promise.reject("BAD_PDF", "PDF has no renderable pages")
                        return
                    }
                    DebugLog.d(NAME, "Rasterized PDF to ${pages.size} JPEG page(s)")
                    // One job per page: the printer takes a single image per job.
                    var firstId = -1
                    pages.forEach { jpeg ->
                        val job = printer.printJob(
                            ByteArrayInputStream(jpeg), DocumentFormat.JPEG, copies(numCopies),
                        )
                        val id = runCatching { job.id }.getOrDefault(-1)
                        if (firstId == -1) firstId = id
                    }
                    firstId
                }

                else -> {
                    promise.reject(
                        "IPP_ERROR",
                        "Printer supports none of application/pdf or image/jpeg (got: $supported)",
                    )
                    return
                }
            }

            promise.resolve(Arguments.createMap().apply {
                putBoolean("ok", true)
                putInt("jobId", jobId)
            })
        } catch (e: Exception) {
            DebugLog.errorProduction(NAME, "IPP print failed: ${e.message}")
            promise.reject("PRINT_FAILED", e.message ?: "Print failed", e)
        }
    }

    /**
     * Render each page of [pdfBytes] to a JPEG using Android's built-in PdfRenderer.
     * PdfRenderer needs a seekable file, so the bytes are staged in the cache dir.
     */
    private fun renderPdfToJpegPages(pdfBytes: ByteArray, dpi: Int = RENDER_DPI): List<ByteArray> {
        val temp = File.createTempFile("ippprint_", ".pdf", reactApplicationContext.cacheDir)
        try {
            temp.writeBytes(pdfBytes)
            ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    return (0 until renderer.pageCount).map { index ->
                        renderer.openPage(index).use { page ->
                            // PDF points are 1/72 inch — scale to the target DPI.
                            val widthPx = page.width * dpi / 72
                            val heightPx = page.height * dpi / 72
                            val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                            try {
                                // PdfRenderer leaves untouched areas transparent → JPEG would go black.
                                Canvas(bitmap).drawColor(Color.WHITE)
                                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                                ByteArrayOutputStream().use { out ->
                                    bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                                    out.toByteArray()
                                }
                            } finally {
                                bitmap.recycle()
                            }
                        }
                    }
                }
            }
        } catch (e: SecurityException) {
            // Password-protected PDF
            throw IllegalArgumentException("PDF is password-protected", e)
        } finally {
            temp.delete()
        }
    }

    private fun uriFor(address: String, port: Int): URI {
        val safePort = if (port in 1..65535) port else 631
        return URI.create("ipp://$address:$safePort/ipp/print")
    }

    /** Distinguish "can't reach the printer" from "printer rejected the job". */
    private fun reachabilityCode(e: Throwable): String {
        var cause: Throwable? = e
        while (cause != null) {
            when (cause) {
                is UnknownHostException, is ConnectException, is SocketTimeoutException ->
                    return "PRINTER_UNREACHABLE"
            }
            cause = cause.cause
        }
        return "IPP_ERROR"
    }

    private fun buildTestPdf(): ByteArray {
        val document = PdfDocument()
        try {
            // A4 at 72dpi ≈ 595 x 842 pt
            val pageInfo = PdfDocument.PageInfo.Builder(595, 842, 1).create()
            val page = document.startPage(pageInfo)
            val paint = Paint().apply { textSize = 24f }
            page.canvas.drawText("FreeKiosk test print", 72f, 96f, paint)
            paint.textSize = 14f
            page.canvas.drawText(
                "Printed ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}",
                72f, 132f, paint,
            )
            document.finishPage(page)
            val out = ByteArrayOutputStream()
            document.writeTo(out)
            return out.toByteArray()
        } finally {
            document.close()
        }
    }

    companion object {
        const val NAME = "IppPrintModule"
        private const val MIME_PDF = "application/pdf"
        private const val MIME_JPEG = "image/jpeg"

        /**
         * Caps both connect and read (gmuth applies IppConfig.timeout to both), replacing the
         * library's 30s default. The page gives a job 45s before declaring the ack lost, so
         * failing here first is what lets an unreachable printer come back as a coded
         * PRINTER_UNREACHABLE the page can safely retry, rather than the two timers racing.
         * Kept well above a rasterized invoice's submit time so a slow print is never
         * mistaken for a sleeping printer.
         */
        private val IPP_TIMEOUT: Duration = Duration.ofSeconds(15)
        /** Render resolution for PDF→JPEG. 200dpi keeps invoice text crisp at a sane bitmap size. */
        private const val RENDER_DPI = 200
        private const val JPEG_QUALITY = 90
    }
}
