package dev.lethewind.picocu

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

data class ScreenshotResultPayload(
    val bytes: ByteArray,
    val contentType: String,
    val width: Int,
    val height: Int,
    val modeUsed: String,
    val windowId: Int?,
    val displayId: Int,
    val durationMs: Long,
    val fallbackNote: String? = null,
    val fullWidth: Int = width,
    val fullHeight: Int = height,
    val zoomBounds: ScreenRegion? = null,
    /** "unchanged" (empty [bytes]) / "full" / "roi" when a diff session was requested, else null. */
    val diffMode: String? = null,
    val dirtyBounds: ScreenRegion? = null,
    /** Commit to [ScreenDiffTracker] only once every guard re-check has passed. */
    val pendingFrame: ScreenDiffTracker.PendingFrame? = null,
)

/** Optional diff / zoom post-processing applied after the sensitive-screen checks passed. */
data class ScreenshotRefinement(
    val zoom: ScreenRegion? = null,
    val diffSession: String? = null,
    val diffTracker: ScreenDiffTracker? = null,
)

sealed class ScreenshotOutcome {
    data class Success(val payload: ScreenshotResultPayload) : ScreenshotOutcome()
    data class SensitiveBlocked(val ruleId: String, val error: String) : ScreenshotOutcome()
    data class InvalidRequest(val error: String, val errorCode: String = "INVALID_SCREENSHOT_MODE") : ScreenshotOutcome()
    data class Failure(val error: String, val code: Int) : ScreenshotOutcome()
}

internal sealed class RawCaptureResult {
    data class Ok(val bitmap: Bitmap) : RawCaptureResult()
    data class Err(val code: Int) : RawCaptureResult()
    data class Blocked(val verdict: GuardVerdict.Deny) : RawCaptureResult()
}

private class BitmapPixelSource(private val bitmap: Bitmap) : PixelSource {
    override val width: Int = bitmap.width
    override val height: Int = bitmap.height
    override fun readPixels(x: Int, y: Int, columns: Int, rows: Int, out: IntArray) =
        bitmap.getPixels(out, 0, columns, x, y, columns, rows)
}

internal interface ScreenshotCaptureBackend {
    suspend fun captureWindow(service: AccessibilityService?, windowId: Int): RawCaptureResult
    suspend fun captureDisplay(service: AccessibilityService?, displayId: Int): RawCaptureResult
    fun encode(bitmap: Bitmap, format: String, quality: Int, maxWidth: Int?): Triple<ByteArray, String, Pair<Int, Int>>
    fun pixels(bitmap: Bitmap): PixelSource = BitmapPixelSource(bitmap)
    fun crop(bitmap: Bitmap, region: ScreenRegion): Bitmap =
        Bitmap.createBitmap(bitmap, region.x, region.y, region.width, region.height)
}

class ScreenshotCapture internal constructor(
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val backend: ScreenshotCaptureBackend? = null,
) {
    constructor() : this(sdkIntProvider = { Build.VERSION.SDK_INT }, backend = null)

    private val captureMutex = Mutex()

    @Volatile
    var lastStatusSummary: String? = null
        private set

    suspend fun capture(
        service: AccessibilityService,
        mode: String = "auto",
        windowId: Int? = null,
        displayId: Int = Display.DEFAULT_DISPLAY,
        format: String = "png",
        quality: Int = 85,
        maxWidth: Int? = null,
        beforeDisplayCapture: (() -> GuardVerdict)? = null,
        afterCaptureCheck: ((modeUsed: String) -> GuardVerdict)? = null,
        refinement: ScreenshotRefinement = ScreenshotRefinement(),
    ): ScreenshotOutcome = captureInternal(
        service = service,
        mode = mode,
        windowId = windowId,
        displayId = displayId,
        format = format,
        quality = quality,
        maxWidth = maxWidth,
        beforeDisplayCapture = beforeDisplayCapture,
        afterCaptureCheck = afterCaptureCheck,
        refinement = refinement,
    )

    internal suspend fun captureInternal(
        service: AccessibilityService?,
        mode: String = "auto",
        windowId: Int? = null,
        displayId: Int = Display.DEFAULT_DISPLAY,
        format: String = "png",
        quality: Int = 85,
        maxWidth: Int? = null,
        beforeDisplayCapture: (() -> GuardVerdict)? = null,
        afterCaptureCheck: ((modeUsed: String) -> GuardVerdict)? = null,
        refinement: ScreenshotRefinement = ScreenshotRefinement(),
    ): ScreenshotOutcome = captureMutex.withLock {
        val startMs = System.currentTimeMillis()
        val normalizedMode = normalizeAndValidateMode(mode)
            ?: return@withLock ScreenshotOutcome.InvalidRequest(
                error = "Unsupported screenshot mode '$mode'; expected one of: ${ALLOWED_MODES.sorted().joinToString(", ")}",
                errorCode = "INVALID_SCREENSHOT_MODE",
            )
        val sdkInt = sdkIntProvider()
        val canWindow = sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

        var fallbackNote: String? = null
        var result: Pair<Bitmap, String>? = null
        var lastError: String = "Screenshot failed"

        val tryWindowFirst = (normalizedMode == "window" || (normalizedMode == "auto" && canWindow && windowId != null))
        if (tryWindowFirst) {
            if (!canWindow) {
                return@withLock ScreenshotOutcome.Failure(
                    "takeScreenshotOfWindow requires Android 14 (API 34+), current API=$sdkInt",
                    -2,
                )
            }
            if (windowId == null) {
                return@withLock ScreenshotOutcome.Failure("window mode requires a valid windowId", -3)
            }
            when (val r = ops.captureWindow(service, windowId)) {
                is RawCaptureResult.Blocked -> return@withLock blockedOutcome("window($windowId)", r.verdict)
                is RawCaptureResult.Ok -> result = r.bitmap to "window"
                is RawCaptureResult.Err -> {
                    // Never fall back to display screenshot when window has FLAG_SECURE (code 6)
                    if (r.code == ERROR_SECURE_WINDOW) {
                        val secErr = "window($windowId) capture blocked: SECURE_WINDOW (FLAG_SECURE)"
                        lastStatusSummary = secErr
                        return@withLock ScreenshotOutcome.SensitiveBlocked(
                            ruleId = "window.flag_secure",
                            error = secErr,
                        )
                    }
                    lastError = "window($windowId) capture failed: ${errorName(r.code)} (code=${r.code})"
                    if (normalizedMode == "window") {
                        lastStatusSummary = lastError
                        return@withLock ScreenshotOutcome.Failure(lastError, r.code)
                    }
                    fallbackNote = lastError
                }
            }
        }

        if (result == null) {
            // Mandatory full-display sensitive screen re-check immediately before ANY display capture
            // (including mode=display, mode=auto on API < 34, mode=auto with null windowId,
            // and mode=auto falling back from a failed window capture).
            val preDisplayVerdict = beforeDisplayCapture?.invoke()
            if (preDisplayVerdict is GuardVerdict.Deny) {
                return@withLock blockedOutcome("display($displayId)", preDisplayVerdict)
            }

            when (val r = captureDisplayWithRetry(service, displayId, beforeDisplayCapture)) {
                is RawCaptureResult.Blocked -> return@withLock blockedOutcome("display($displayId)", r.verdict)
                is RawCaptureResult.Ok -> result = r.bitmap to "display"
                is RawCaptureResult.Err -> {
                    val dispErr = "display($displayId) capture failed: ${errorName(r.code)} (code=${r.code})"
                    val combined = if (fallbackNote != null) "$fallbackNote; fallback $dispErr" else dispErr
                    lastStatusSummary = combined
                    return@withLock ScreenshotOutcome.Failure(combined, r.code)
                }
            }
        }

        val (rawBitmap, modeUsed) = result

        // Post-capture sensitive check using the ACTUAL modeUsed (window vs display)
        val postVerdict = afterCaptureCheck?.invoke(modeUsed)
        if (postVerdict is GuardVerdict.Deny) {
            runCatching { rawBitmap.recycle() }
            val blockedErr = "screenshot($modeUsed) discarded by post-capture guard (rule=${postVerdict.ruleId}): ${postVerdict.reason}"
            lastStatusSummary = blockedErr
            return@withLock ScreenshotOutcome.SensitiveBlocked(
                ruleId = postVerdict.ruleId,
                error = blockedErr,
            )
        }

        // From here on the frame has passed pre- and post-capture checks.
        val zoom = refinement.zoom
        val session = refinement.diffSession
        val tracker = refinement.diffTracker
        var fullSize: Pair<Int, Int>? = null
        var diffMode: String? = null
        var dirtyBounds: ScreenRegion? = null
        var pendingFrame: ScreenDiffTracker.PendingFrame? = null
        var cropped: Bitmap? = null
        val encodedTriple = try {
            var region: ScreenRegion? = null
            if (zoom != null || (session != null && tracker != null)) {
                val pixels = ops.pixels(rawBitmap)
                fullSize = pixels.width to pixels.height
                if (zoom != null && !zoom.fitsWithin(pixels.width, pixels.height)) {
                    return@withLock ScreenshotOutcome.InvalidRequest(
                        error = "zoom=${zoom.headerValue} is outside the captured ${pixels.width}x${pixels.height} image",
                        errorCode = "ZOOM_OUT_OF_BOUNDS",
                    )
                }
                region = zoom
                if (session != null && tracker != null) {
                    val area = zoom ?: ScreenRegion(0, 0, pixels.width, pixels.height)
                    val scope = "$modeUsed|${if (modeUsed == "window") windowId else displayId}|${pixels.width}x${pixels.height}"
                    val analysis = tracker.analyze(session, scope, pixels, area)
                    pendingFrame = analysis.pending
                    when (val change = analysis.change) {
                        ScreenDiffTracker.Change.Unchanged -> {
                            lastStatusSummary = "mode=$modeUsed diff=unchanged ${pixels.width}x${pixels.height} 0B"
                            return@withLock ScreenshotOutcome.Success(
                                ScreenshotResultPayload(
                                    bytes = ByteArray(0),
                                    contentType = "application/json",
                                    width = pixels.width,
                                    height = pixels.height,
                                    modeUsed = modeUsed,
                                    windowId = if (modeUsed == "window") windowId else null,
                                    displayId = displayId,
                                    durationMs = System.currentTimeMillis() - startMs,
                                    fallbackNote = fallbackNote,
                                    zoomBounds = zoom,
                                    diffMode = DIFF_MODE_UNCHANGED,
                                    pendingFrame = analysis.pending,
                                ),
                            )
                        }
                        ScreenDiffTracker.Change.Full -> diffMode = "full"
                        is ScreenDiffTracker.Change.Roi -> {
                            diffMode = "roi"
                            dirtyBounds = change.bounds
                            region = change.bounds
                        }
                    }
                }
            }
            cropped = region?.let { ops.crop(rawBitmap, it) }
            ops.encode(cropped ?: rawBitmap, format, quality, maxWidth)
        } finally {
            if (cropped != null && cropped !== rawBitmap) runCatching { cropped.recycle() }
            runCatching { rawBitmap.recycle() }
        }
        val (encoded, contentType, dims) = encodedTriple
        val (outWidth, outHeight) = dims

        val durationMs = System.currentTimeMillis() - startMs
        val summary = "mode=$modeUsed win=${windowId ?: "-"} ${outWidth}x${outHeight} ${encoded.size}B in ${durationMs}ms" +
            (if (fallbackNote != null) " (fallback: $fallbackNote)" else "")
        lastStatusSummary = summary

        ScreenshotOutcome.Success(
            ScreenshotResultPayload(
                bytes = encoded,
                contentType = contentType,
                width = outWidth,
                height = outHeight,
                modeUsed = modeUsed,
                windowId = if (modeUsed == "window") windowId else null,
                displayId = displayId,
                durationMs = durationMs,
                fallbackNote = fallbackNote,
                fullWidth = fullSize?.first ?: outWidth,
                fullHeight = fullSize?.second ?: outHeight,
                zoomBounds = zoom,
                diffMode = diffMode,
                dirtyBounds = dirtyBounds,
                pendingFrame = pendingFrame,
            )
        )
    }

    private fun blockedOutcome(target: String, verdict: GuardVerdict.Deny): ScreenshotOutcome.SensitiveBlocked {
        val msg = "$target capture blocked before capture (rule=${verdict.ruleId}): ${verdict.reason}"
        lastStatusSummary = msg
        return ScreenshotOutcome.SensitiveBlocked(ruleId = verdict.ruleId, error = msg)
    }

    private val ops: ScreenshotCaptureBackend = backend ?: PlatformBackend()

    private inner class PlatformBackend : ScreenshotCaptureBackend {
        override suspend fun captureWindow(service: AccessibilityService?, windowId: Int): RawCaptureResult =
            captureWindowWithRetry(service!!, windowId)

        override suspend fun captureDisplay(service: AccessibilityService?, displayId: Int): RawCaptureResult =
            captureDisplayOnce(service!!, displayId)

        override fun encode(bitmap: Bitmap, format: String, quality: Int, maxWidth: Int?): Triple<ByteArray, String, Pair<Int, Int>> {
            val scaled = downscaleIfNeeded(bitmap, maxWidth)
            try {
                val (bytes, contentType) = encodeBitmap(scaled, format, quality)
                return Triple(bytes, contentType, scaled.width to scaled.height)
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
        }
    }

    private suspend fun captureWindowWithRetry(service: AccessibilityService, windowId: Int): RawCaptureResult {
        val first = captureWindowOnce(service, windowId)
        if (first is RawCaptureResult.Err && first.code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
            delay(450L)
            return captureWindowOnce(service, windowId)
        }
        return first
    }

    /** The screen can change during the rate-limit wait, so the pre-capture check is repeated before retrying. */
    private suspend fun captureDisplayWithRetry(
        service: AccessibilityService?,
        displayId: Int,
        recheck: (() -> GuardVerdict)?,
    ): RawCaptureResult {
        val first = ops.captureDisplay(service, displayId)
        if (first is RawCaptureResult.Err && first.code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
            delay(450L)
            val verdict = recheck?.invoke()
            if (verdict is GuardVerdict.Deny) return RawCaptureResult.Blocked(verdict)
            return ops.captureDisplay(service, displayId)
        }
        return first
    }

    private suspend fun captureWindowOnce(service: AccessibilityService, windowId: Int): RawCaptureResult {
        if (sdkIntProvider() < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return RawCaptureResult.Err(-2)
        }
        val deferred = CompletableDeferred<RawCaptureResult>()
        val executor = service.mainExecutor
        try {
            service.takeScreenshotOfWindow(
                windowId,
                executor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        val bmp = extractSoftwareBitmap(screenshot)
                        if (bmp != null) {
                            deferred.complete(RawCaptureResult.Ok(bmp))
                        } else {
                            deferred.complete(RawCaptureResult.Err(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        deferred.complete(RawCaptureResult.Err(errorCode))
                    }
                },
            )
        } catch (_: Throwable) {
            deferred.complete(RawCaptureResult.Err(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
        }
        return withTimeoutOrNull(8_000L) { deferred.await() } ?: RawCaptureResult.Err(-4)
    }

    private suspend fun captureDisplayOnce(service: AccessibilityService, displayId: Int): RawCaptureResult {
        val deferred = CompletableDeferred<RawCaptureResult>()
        val executor = service.mainExecutor
        try {
            service.takeScreenshot(
                displayId,
                executor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        val bmp = extractSoftwareBitmap(screenshot)
                        if (bmp != null) {
                            deferred.complete(RawCaptureResult.Ok(bmp))
                        } else {
                            deferred.complete(RawCaptureResult.Err(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        deferred.complete(RawCaptureResult.Err(errorCode))
                    }
                },
            )
        } catch (_: Throwable) {
            deferred.complete(RawCaptureResult.Err(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
        }
        return withTimeoutOrNull(8_000L) { deferred.await() } ?: RawCaptureResult.Err(-4)
    }

    private fun extractSoftwareBitmap(screenshot: AccessibilityService.ScreenshotResult): Bitmap? {
        val hb = screenshot.hardwareBuffer
        return try {
            val wrapped = Bitmap.wrapHardwareBuffer(hb, screenshot.colorSpace) ?: return null
            try {
                wrapped.copy(Bitmap.Config.ARGB_8888, false)
            } finally {
                wrapped.recycle()
            }
        } finally {
            hb.close()
        }
    }

    private fun downscaleIfNeeded(bitmap: Bitmap, maxWidth: Int?): Bitmap {
        if (maxWidth == null || maxWidth <= 0 || bitmap.width <= maxWidth) return bitmap
        val ratio = maxWidth.toFloat() / bitmap.width.toFloat()
        val targetHeight = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, maxWidth, targetHeight, true)
    }

    private fun encodeBitmap(bitmap: Bitmap, format: String, quality: Int): Pair<ByteArray, String> {
        val out = ByteArrayOutputStream(64 * 1024)
        val q = quality.coerceIn(10, 100)
        return when (format.lowercase()) {
            "jpg", "jpeg" -> {
                bitmap.compress(Bitmap.CompressFormat.JPEG, q, out)
                out.toByteArray() to "image/jpeg"
            }
            "webp" -> {
                bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, q, out)
                out.toByteArray() to "image/webp"
            }
            else -> {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray() to "image/png"
            }
        }
    }

    sealed interface RefinementParse {
        data class Ok(val refinement: ScreenshotRefinement) : RefinementParse
        data class Invalid(val error: String, val errorCode: String) : RefinementParse
    }

    companion object {
        const val DIFF_MODE_UNCHANGED = "unchanged"
        const val ERROR_SECURE_WINDOW = 6
        val ALLOWED_MODES = setOf("auto", "window", "display")

        /** Parses the optional `diff` / `session` / `zoom` query parameters before anything is captured. */
        fun parseRefinement(query: Map<String, String>, tracker: ScreenDiffTracker): RefinementParse {
            val zoom = query["zoom"]?.let { raw ->
                ScreenRegion.parse(raw) ?: return RefinementParse.Invalid(
                    "zoom must be x,y,w,h with x,y >= 0 and ${ScreenRegion.MIN_SIDE} <= w,h <= ${ScreenRegion.MAX_SIDE}",
                    "INVALID_ZOOM",
                )
            }
            if (query["diff"] != "true" && query["diff"] != "1") return RefinementParse.Ok(ScreenshotRefinement(zoom = zoom))
            val session = query["session"]?.trim()
            if (!ScreenDiffTracker.isValidSession(session)) {
                return RefinementParse.Invalid(
                    "diff=true needs session=<id> (1-64 chars of A-Z a-z 0-9 . _ : -), unique per client",
                    "INVALID_DIFF_SESSION",
                )
            }
            return RefinementParse.Ok(ScreenshotRefinement(zoom = zoom, diffSession = session, diffTracker = tracker))
        }

        fun normalizeAndValidateMode(rawMode: String?): String? {
            if (rawMode == null) return "auto"
            val norm = rawMode.trim().lowercase()
            if (norm.isEmpty()) return "auto"
            return if (norm in ALLOWED_MODES) norm else null
        }

        /**
         * Resolves the pre-capture [GuardOperation] for a validated screenshot mode.
         * Any path that will directly capture the display (mode=display, mode=auto on API < 34,
         * or mode=auto without a resolved windowId) MUST run full-display sensitivity check.
         */
        fun resolveInitialGuardOperation(
            validatedMode: String,
            sdkInt: Int,
            resolvedWindowId: Int?,
        ): GuardOperation {
            if (validatedMode == "display") return GuardOperation.SCREENSHOT_DISPLAY
            if (validatedMode == "window") return GuardOperation.SCREENSHOT_WINDOW
            val canWindow = sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            return if (canWindow && resolvedWindowId != null) {
                GuardOperation.SCREENSHOT_WINDOW
            } else {
                GuardOperation.SCREENSHOT_DISPLAY
            }
        }

        fun errorName(code: Int): String = when (code) {
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "INTERNAL_ERROR"
            AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "NO_ACCESSIBILITY_ACCESS"
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "INTERVAL_TIME_SHORT"
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "INVALID_DISPLAY"
            5 -> "INVALID_WINDOW"
            6 -> "SECURE_WINDOW"
            -4 -> "TIMEOUT"
            else -> "ERROR_$code"
        }
    }
}
