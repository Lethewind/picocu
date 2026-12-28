package dev.lethewind.picocu

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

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
    sealed class Error : ScreenshotOutcome()
    data class SensitiveBlocked(val ruleId: String, val error: String, val screenshotCode: Int? = null) : Error()
    data class InvalidRequest(val error: String, val errorCode: String = "INVALID_SCREENSHOT_MODE") : Error()
    data class Failure(val error: String, val code: Int) : Error() {
        internal val issue = ScreenshotIssue.fromCode(code)
        val errorCode = ScreenshotCapture.errorCode(code)
        val retryable = issue?.retryable == true
    }
}

/** Keep Android callback codes intact. Local failures have their own negative codes. */
internal enum class ScreenshotIssue(
    val code: Int,
    val reason: String,
    val retryable: Boolean = false,
    val allowDisplayFallback: Boolean = false,
) {
    INTERNAL_ERROR(
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR,
        "Android could not capture the surface. Check the accessibility connection and target visibility.",
        retryable = true, allowDisplayFallback = true,
    ),
    NO_ACCESSIBILITY_ACCESS(
        AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS,
        "Android denied accessibility access. Check the PicoCU service and screenshot permission.",
    ),
    INTERVAL_TIME_SHORT(
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT,
        "Android rate limit persisted after one retry. Wait before requesting another screenshot.",
        retryable = true,
    ),
    INVALID_DISPLAY(
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY,
        "Display unavailable or private. Check display IDs with pico-cu windows and set --display.",
    ),
    INVALID_WINDOW(
        ScreenshotCapture.ERROR_INVALID_WINDOW,
        "The window ID is stale or invalid. Run pico-cu windows and select --window again.",
        allowDisplayFallback = true,
    ),
    SECURE_WINDOW(ScreenshotCapture.ERROR_SECURE_WINDOW, "FLAG_SECURE protects this content. Capture blocked."),
    UNSUPPORTED_API(-2, "Window capture requires Android 14 (API 34+).", allowDisplayFallback = true),
    WINDOW_REQUIRED(-3, "No target window. Run pico-cu windows and select --window or --pkg."),
    TIMEOUT(-4, "Screenshot timed out after 8 seconds. Check the service and retry.", retryable = true, allowDisplayFallback = true),
    SECURITY_EXCEPTION(-5, "Android denied the screenshot request. Check accessibility and screenshot permissions."),
    REQUEST_FAILED(-6, "The accessibility screenshot call failed. Check service status and target IDs."),
    BITMAP_FAILED(-7, "Could not copy the hardware buffer into a software bitmap. Check the surface format and available memory."),
    ENCODE_FAILED(-8, "Image processing or compression failed. Try --format png or a smaller --max-width."),
    WINDOW_LOOKUP_FAILED(-9, "Could not resolve the accessibility window. Check service status and run pico-cu windows."),
    TRANSPARENT_FRAME(
        -10,
        "检测到全透明空帧，PICO OS 6.4 空间合成器不支持无障碍整屏截图，请改用 --target pico shot --mode pico-xr --cleanup -o shot.jpg",
    );

    companion object {
        fun fromCode(code: Int): ScreenshotIssue? = entries.firstOrNull { it.code == code }
    }
}

internal sealed class RawCaptureResult {
    data class Ok(val bitmap: Bitmap) : RawCaptureResult()
    data class Err(val code: Int, val exceptionType: String? = null) : RawCaptureResult() {
        constructor(issue: ScreenshotIssue, cause: Throwable? = null) : this(issue.code, cause?.javaClass?.simpleName)
    }
    data class Blocked(val verdict: GuardVerdict.Deny) : RawCaptureResult()
}

private class BitmapPixelSource(private val bitmap: Bitmap) : PixelSource {
    override val width: Int = bitmap.width
    override val height: Int = bitmap.height
    override fun readPixels(x: Int, y: Int, columns: Int, rows: Int, out: IntArray) =
        bitmap.getPixels(out, 0, columns, x, y, columns, rows)
}

/** Check the original ARGB pixels before a crop, diff or lossy encoder can hide the empty frame. */
private fun PixelSource.isFullyTransparent(): Boolean {
    val stripRows = 8
    val strip = IntArray(width * minOf(stripRows, height))
    for (y in 0 until height step stripRows) {
        val rows = minOf(stripRows, height - y)
        readPixels(0, y, width, rows, strip)
        for (i in 0 until width * rows) {
            if (strip[i] ushr 24 != 0) return false
        }
    }
    return true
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

        val tryWindowFirst = (normalizedMode == "window" || (normalizedMode == "auto" && canWindow && windowId != null))
        if (tryWindowFirst) {
            if (!canWindow) {
                return@withLock failure("window (API $sdkInt)", RawCaptureResult.Err(ScreenshotIssue.UNSUPPORTED_API), suggestDisplay = true)
            }
            if (windowId == null) {
                return@withLock failure("window", RawCaptureResult.Err(ScreenshotIssue.WINDOW_REQUIRED))
            }
            val window = captureWithRetry(recheck = { afterCaptureCheck?.invoke("window") }) {
                ops.captureWindow(service, windowId)
            }
            when (window) {
                is RawCaptureResult.Blocked -> return@withLock blockedOutcome("window($windowId)", window.verdict)
                is RawCaptureResult.Ok -> result = window.bitmap to "window"
                is RawCaptureResult.Err -> {
                    val cause = failure("window($windowId)", window, suggestDisplay = normalizedMode == "window")
                    if (normalizedMode == "window" || cause !is ScreenshotOutcome.Failure || cause.issue?.allowDisplayFallback != true) {
                        return@withLock cause
                    }
                    fallbackNote = cause.error
                }
            }
        }

        if (result == null) {
            // Mandatory full-display sensitive screen re-check immediately before ANY display capture
            // (including mode=display, mode=auto on API < 34, mode=auto with null windowId,
            // and mode=auto falling back from a failed window capture).
            val preDisplayVerdict = checkGuard(beforeDisplayCapture)
            if (preDisplayVerdict is GuardVerdict.Deny) {
                return@withLock blockedOutcome("display($displayId)", preDisplayVerdict)
            }

            val display = captureWithRetry(recheck = beforeDisplayCapture) {
                ops.captureDisplay(service, displayId)
            }
            when (display) {
                is RawCaptureResult.Blocked -> return@withLock blockedOutcome("display($displayId)", display.verdict)
                is RawCaptureResult.Ok -> result = display.bitmap to "display"
                is RawCaptureResult.Err -> return@withLock failure("display($displayId)", display, fallbackNote)
            }
        }

        val (rawBitmap, modeUsed) = result

        val zoom = refinement.zoom
        val session = refinement.diffSession
        val tracker = refinement.diffTracker
        var fullSize: Pair<Int, Int>? = null
        var diffMode: String? = null
        var dirtyBounds: ScreenRegion? = null
        var pendingFrame: ScreenDiffTracker.PendingFrame? = null
        var cropped: Bitmap? = null
        val encodedTriple = try {
            val postVerdict = checkGuard { afterCaptureCheck?.invoke(modeUsed) }
            if (postVerdict is GuardVerdict.Deny) {
                return@withLock blockedOutcome("screenshot($modeUsed)", postVerdict)
            }
            var region: ScreenRegion? = null
            val checkAlpha = normalizedMode == "display" || normalizedMode == "auto"
            if (checkAlpha || zoom != null || (session != null && tracker != null)) {
                val pixels = ops.pixels(rawBitmap)
                if (zoom != null && !zoom.fitsWithin(pixels.width, pixels.height)) {
                    return@withLock ScreenshotOutcome.InvalidRequest(
                        error = "zoom=${zoom.headerValue} is outside the captured ${pixels.width}x${pixels.height} image",
                        errorCode = "ZOOM_OUT_OF_BOUNDS",
                    )
                }
                if (checkAlpha && pixels.isFullyTransparent()) {
                    return@withLock failure(modeUsed, RawCaptureResult.Err(ScreenshotIssue.TRANSPARENT_FRAME), fallbackNote)
                }
                fullSize = pixels.width to pixels.height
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
            ops.encode(cropped ?: rawBitmap, format, quality, maxWidth).also {
                check(it.first.isNotEmpty()) { "Encoder returned an empty image" }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return@withLock failure(modeUsed, RawCaptureResult.Err(ScreenshotIssue.ENCODE_FAILED, e), fallbackNote)
        } catch (e: OutOfMemoryError) {
            return@withLock failure(modeUsed, RawCaptureResult.Err(ScreenshotIssue.ENCODE_FAILED, e), fallbackNote)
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

    internal fun failure(
        target: String,
        err: RawCaptureResult.Err,
        fallbackNote: String? = null,
        suggestDisplay: Boolean = false,
    ): ScreenshotOutcome.Error {
        val issue = ScreenshotIssue.fromCode(err.code)
        val message = buildString {
            if (fallbackNote != null) append("$fallbackNote Fallback: ")
            append("$target capture failed: ${errorCode(err.code)} (code=${err.code})")
            err.exceptionType?.let { append(" [$it]") }
            append(". ")
            append(issue?.reason ?: "Unknown screenshot error. Check service status and target IDs.")
            if (suggestDisplay && issue?.allowDisplayFallback == true) {
                append(" For guarded full-display capture try --mode auto or --mode display.")
            }
        }
        lastStatusSummary = message
        if (issue == ScreenshotIssue.SECURE_WINDOW) {
            return ScreenshotOutcome.SensitiveBlocked(SensitiveScreenGuard.RULE_FLAG_SECURE, message, err.code)
        }
        return ScreenshotOutcome.Failure(message, err.code)
    }

    private fun checkGuard(check: (() -> GuardVerdict?)?): GuardVerdict? = try {
        check?.invoke()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        GuardVerdict.Deny(SensitiveScreenGuard.RULE_INTERNAL_ERROR, "Could not verify screenshot safety")
    }

    private fun blockedOutcome(target: String, verdict: GuardVerdict.Deny): ScreenshotOutcome.SensitiveBlocked {
        val msg = "$target capture blocked (rule=${verdict.ruleId})"
        lastStatusSummary = msg
        return ScreenshotOutcome.SensitiveBlocked(ruleId = verdict.ruleId, error = msg)
    }

    /** The initial attempt and the single retry share a deadline, including the guard recheck. */
    private suspend fun captureWithRetry(
        recheck: (() -> GuardVerdict?)?,
        capture: suspend () -> RawCaptureResult,
    ): RawCaptureResult = try {
        withTimeoutOrNull(8_000L) {
            val first = capture()
            if (first !is RawCaptureResult.Err || first.code != AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                return@withTimeoutOrNull first
            }
            delay(450L)
            val verdict = checkGuard(recheck)
            if (verdict is GuardVerdict.Deny) RawCaptureResult.Blocked(verdict) else capture()
        } ?: RawCaptureResult.Err(ScreenshotIssue.TIMEOUT)
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: SecurityException) {
        RawCaptureResult.Err(ScreenshotIssue.SECURITY_EXCEPTION, e)
    } catch (e: Exception) {
        RawCaptureResult.Err(ScreenshotIssue.REQUEST_FAILED, e)
    }

    private val ops: ScreenshotCaptureBackend = backend ?: PlatformBackend()

    private inner class PlatformBackend : ScreenshotCaptureBackend {
        private val executor = Dispatchers.Default.asExecutor()

        override suspend fun captureWindow(service: AccessibilityService?, windowId: Int): RawCaptureResult {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                return RawCaptureResult.Err(ScreenshotIssue.UNSUPPORTED_API)
            }
            return awaitScreenshot { callback -> service!!.takeScreenshotOfWindow(windowId, executor, callback) }
        }

        override suspend fun captureDisplay(service: AccessibilityService?, displayId: Int): RawCaptureResult =
            awaitScreenshot { callback -> service!!.takeScreenshot(displayId, executor, callback) }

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

    internal suspend fun awaitScreenshot(
        request: (AccessibilityService.TakeScreenshotCallback) -> Unit,
    ): RawCaptureResult = suspendCancellableCoroutine { continuation ->
        val delivered = AtomicBoolean()
        request(object : AccessibilityService.TakeScreenshotCallback {
            override fun onFailure(errorCode: Int) {
                if (delivered.compareAndSet(false, true)) {
                    continuation.resumeWith(Result.success(RawCaptureResult.Err(errorCode)))
                }
            }

            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                // Android can deliver a frame after cancellation or timeout. Always close its buffer.
                if (!delivered.compareAndSet(false, true) || !continuation.isActive) {
                    runCatching { screenshot.hardwareBuffer.close() }
                    return
                }
                val result = try {
                    val bitmap = screenshot.hardwareBuffer.use { buffer ->
                        val wrapped = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace) ?: return@use null
                        try {
                            wrapped.copy(Bitmap.Config.ARGB_8888, false)
                        } finally {
                            wrapped.recycle()
                        }
                    }
                    if (bitmap == null) RawCaptureResult.Err(ScreenshotIssue.BITMAP_FAILED) else RawCaptureResult.Ok(bitmap)
                } catch (ce: CancellationException) {
                    continuation.cancel(ce)
                    return
                } catch (e: Exception) {
                    RawCaptureResult.Err(ScreenshotIssue.BITMAP_FAILED, e)
                } catch (e: OutOfMemoryError) {
                    RawCaptureResult.Err(ScreenshotIssue.BITMAP_FAILED, e)
                }
                continuation.resume(result) { _, dropped, _ ->
                    if (dropped is RawCaptureResult.Ok) dropped.bitmap.recycle()
                }
            }
        })
    }

    private fun downscaleIfNeeded(bitmap: Bitmap, maxWidth: Int?): Bitmap {
        if (maxWidth == null || maxWidth <= 0 || bitmap.width <= maxWidth) return bitmap
        val ratio = maxWidth.toFloat() / bitmap.width.toFloat()
        val targetHeight = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, maxWidth, targetHeight, true)
    }

    private fun encodeBitmap(bitmap: Bitmap, format: String, quality: Int): Pair<ByteArray, String> {
        val out = ByteArrayOutputStream(64 * 1024)
        val (codec, contentType) = when (format.lowercase()) {
            "jpg", "jpeg" -> Bitmap.CompressFormat.JPEG to "image/jpeg"
            "webp" -> Bitmap.CompressFormat.WEBP_LOSSY to "image/webp"
            else -> Bitmap.CompressFormat.PNG to "image/png"
        }
        val q = if (codec == Bitmap.CompressFormat.PNG) 100 else quality.coerceIn(10, 100)
        check(bitmap.compress(codec, q, out)) { "Bitmap.compress failed" }
        return out.toByteArray() to contentType
    }

    sealed interface RefinementParse {
        data class Ok(val refinement: ScreenshotRefinement) : RefinementParse
        data class Invalid(val error: String, val errorCode: String) : RefinementParse
    }

    companion object {
        const val DIFF_MODE_UNCHANGED = "unchanged"
        // Android 14 window callback codes, also decoded by clients running on API 32-33.
        const val ERROR_INVALID_WINDOW = 5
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

        fun errorName(code: Int): String = ScreenshotIssue.fromCode(code)?.name ?: "ERROR_$code"

        internal fun errorCode(code: Int): String =
            if (code > 0) "ERROR_TAKE_SCREENSHOT_${errorName(code)}" else "SCREENSHOT_${errorName(code)}"
    }
}
