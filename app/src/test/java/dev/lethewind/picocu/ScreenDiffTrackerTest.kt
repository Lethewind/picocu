package dev.lethewind.picocu

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenDiffTrackerTest {
    private class Frame(override val width: Int, override val height: Int) : PixelSource {
        val px = IntArray(width * height)
        fun fill(x: Int, y: Int, w: Int, h: Int, color: Int) = apply {
            for (j in y until y + h) for (i in x until x + w) px[j * width + i] = color
        }

        override fun readPixels(x: Int, y: Int, columns: Int, rows: Int, out: IntArray) {
            for (j in 0 until rows) System.arraycopy(px, (y + j) * width + x, out, j * columns, columns)
        }
    }

    private fun frame() = Frame(650, 330) // deliberately not a multiple of 64
    private fun opaqueFrame() = frame().apply { px.fill(0xff000000.toInt()) }
    private fun ScreenDiffTracker.step(f: Frame, session: String = "s", scope: String = "w", area: ScreenRegion? = null) =
        analyze(session, scope, f, area ?: ScreenRegion(0, 0, f.width, f.height)).also { commit(it.pending) }.change

    @Test
    fun reportsFullThenUnchangedThenTileAlignedRoiThenFull() {
        val t = ScreenDiffTracker()
        assertEquals(ScreenDiffTracker.Change.Full, t.step(frame()))
        assertEquals(ScreenDiffTracker.Change.Unchanged, t.step(frame()))
        assertEquals(
            ScreenDiffTracker.Change.Roi(ScreenRegion(64, 64, 64, 64)),
            t.step(frame().fill(70, 70, 1, 1, 9)),
        )
        // Last, partial tile is clipped to the bitmap edge
        assertEquals(
            ScreenDiffTracker.Change.Roi(ScreenRegion(640, 320, 10, 10)),
            t.step(frame().fill(70, 70, 1, 1, 9).fill(649, 329, 1, 1, 5)),
        )
        assertEquals(ScreenDiffTracker.Change.Full, t.step(frame().fill(0, 0, 650, 200, 3)))
    }

    @Test
    fun changedScopeOrAreaIsNeverComparedAndRoiUsesFullImageCoordinates() {
        val t = ScreenDiffTracker()
        t.step(frame())
        assertEquals(ScreenDiffTracker.Change.Full, t.step(frame(), scope = "display"))
        val zoom = ScreenRegion(100, 50, 300, 200)
        assertEquals(ScreenDiffTracker.Change.Full, t.step(frame(), scope = "display", area = zoom))
        assertEquals(
            ScreenDiffTracker.Change.Roi(ScreenRegion(100, 50, 64, 64)),
            t.step(frame().fill(101, 51, 2, 2, 1), scope = "display", area = zoom),
        )
    }

    @Test
    fun nothingIsRememberedBeforeCommitAndSessionsAreBoundedLru() {
        val t = ScreenDiffTracker(maxSessions = 8)
        val old = t.analyze("a", "w", frame(), ScreenRegion(0, 0, 650, 330))
        assertEquals(0, t.sessionCount)
        assertEquals(ScreenDiffTracker.Change.Full, t.step(frame().fill(0, 0, 1, 1, 1), session = "a"))
        t.commit(old.pending) // late commit of an older frame must not win
        assertEquals(ScreenDiffTracker.Change.Unchanged, t.step(frame().fill(0, 0, 1, 1, 1), session = "a"))

        for (i in 1..7) t.step(frame(), session = "x$i")
        t.step(frame(), session = "a")
        t.step(frame(), session = "x8")
        assertEquals(8, t.sessionCount)
        assertTrue(t.hasSession("a"))
        assertFalse(t.hasSession("x1"))
    }

    @Test
    fun parsesZoomAndSessionStrictly() {
        assertEquals(ScreenRegion(1, 2, 300, 400), ScreenRegion.parse("1, 2,300,400"))
        for (bad in listOf("", "1,2,3", "1,2,300,400,5", "-1,0,100,100", "0,0,15,100", "0,0,100,4097", "a,0,100,100", "0,0,99999999999,20")) {
            assertNull(bad, ScreenRegion.parse(bad))
        }
        assertFalse(ScreenRegion(Int.MAX_VALUE, 0, 100, 100).fitsWithin(200, 200))
        val t = ScreenDiffTracker()
        fun code(vararg q: Pair<String, String>) =
            (ScreenshotCapture.parseRefinement(mapOf(*q), t) as? ScreenshotCapture.RefinementParse.Invalid)?.errorCode
        assertEquals("INVALID_DIFF_SESSION", code("diff" to "true"))
        assertEquals("INVALID_DIFF_SESSION", code("diff" to "true", "session" to "a b"))
        assertEquals("INVALID_ZOOM", code("zoom" to "0,0,1,1"))
        assertNull(code())
        assertNull(code("diff" to "true", "session" to "agent-1", "zoom" to "0,0,64,64"))
    }

    private fun fakeBitmap() = androidStub(Bitmap::class.java)

    private fun <T : Any> androidStub(type: Class<T>): T {
        val cls = Class.forName("sun.misc.Unsafe")
        val unsafe = cls.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val instance = cls.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type)
        return checkNotNull(type.cast(instance))
    }

    private inner class Backend(var frame: Frame) : ScreenshotCaptureBackend {
        var crops = ArrayList<ScreenRegion>()
        var encodes = 0
        var encodeBytes: () -> ByteArray = { byteArrayOf(1) }
        var windowCalls = 0
        var windowResult: suspend () -> RawCaptureResult = { RawCaptureResult.Ok(fakeBitmap()) }
        var displayResults = ArrayDeque<RawCaptureResult>()
        var displayCalls = 0
        override suspend fun captureWindow(service: AccessibilityService?, windowId: Int): RawCaptureResult {
            windowCalls++
            return windowResult()
        }
        override suspend fun captureDisplay(service: AccessibilityService?, displayId: Int): RawCaptureResult {
            displayCalls++
            return displayResults.removeFirstOrNull() ?: RawCaptureResult.Ok(fakeBitmap())
        }

        override fun encode(bitmap: Bitmap, format: String, quality: Int, maxWidth: Int?): Triple<ByteArray, String, Pair<Int, Int>> {
            encodes++
            return Triple(encodeBytes(), "image/png", 1 to 1)
        }

        override fun pixels(bitmap: Bitmap): PixelSource = frame
        override fun crop(bitmap: Bitmap, region: ScreenRegion): Bitmap = bitmap.also { crops.add(region) }
    }

    @Test
    fun captureAppliesZoomAndDiffAndSkipsEncodingWhenUnchanged() = runBlocking {
        val backend = Backend(frame())
        val cap = ScreenshotCapture({ 34 }, backend)
        val tracker = ScreenDiffTracker()
        suspend fun shot(r: ScreenshotRefinement) = cap.captureInternal(null, "window", windowId = 1, refinement = r)
        suspend fun ok(r: ScreenshotRefinement) = (shot(r) as ScreenshotOutcome.Success).payload.also { p ->
            p.pendingFrame?.let { tracker.commit(it) }
        }
        val diff = ScreenshotRefinement(diffSession = "s", diffTracker = tracker)

        assertEquals("full", ok(diff).diffMode)
        val same = ok(diff)
        assertEquals("unchanged", same.diffMode)
        assertEquals(0, same.bytes.size)
        assertEquals(650 to 330, same.width to same.height)
        assertEquals(1, backend.encodes)

        backend.frame = frame().fill(70, 70, 1, 1, 9)
        val roi = ok(diff)
        assertEquals("roi", roi.diffMode)
        assertEquals("64,64,64,64", roi.dirtyBounds!!.headerValue)
        assertEquals(650 to 330, roi.fullWidth to roi.fullHeight)

        val zoom = ScreenRegion(10, 20, 100, 50)
        assertEquals(zoom, ok(ScreenshotRefinement(zoom = zoom)).zoomBounds)
        assertEquals(listOf(ScreenRegion(64, 64, 64, 64), zoom), backend.crops)
        val outside = shot(ScreenshotRefinement(zoom = ScreenRegion(600, 0, 100, 50)))
        assertEquals("ZOOM_OUT_OF_BOUNDS", (outside as ScreenshotOutcome.InvalidRequest).errorCode)
    }

    @Test
    fun sensitiveFrameIsDiscardedBeforeAnyDiffWork() = runBlocking {
        val tracker = ScreenDiffTracker()
        val backend = Backend(frame())
        val out = ScreenshotCapture({ 34 }, backend).captureInternal(
            null, "window", windowId = 1,
            afterCaptureCheck = { GuardVerdict.Deny("payment.window", "x") },
            refinement = ScreenshotRefinement(ScreenRegion(0, 0, 64, 64), "s", tracker),
        )
        assertTrue(out is ScreenshotOutcome.SensitiveBlocked)
        assertEquals(0, tracker.sessionCount)
        assertEquals(0, backend.encodes + backend.crops.size)
    }

    @Test
    fun rateLimitedDisplayCaptureRechecksGuardBeforeRetry() = runBlocking {
        val short = RawCaptureResult.Err(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT)
        val backend = Backend(opaqueFrame()).apply { displayResults.add(short) }
        var checks = 0
        val blocked = ScreenshotCapture({ 33 }, backend).captureInternal(
            null, "display",
            beforeDisplayCapture = { if (++checks == 1) GuardVerdict.Allow else GuardVerdict.Deny("auth.password_field", "x") },
        )
        assertEquals("auth.password_field", (blocked as ScreenshotOutcome.SensitiveBlocked).ruleId)
        assertEquals(1, backend.displayCalls)

        backend.displayResults.add(short)
        val retried = ScreenshotCapture({ 33 }, backend).captureInternal(null, "display", beforeDisplayCapture = { GuardVerdict.Allow })
        assertTrue(retried is ScreenshotOutcome.Success)
        assertEquals(3, backend.displayCalls)
    }

    private fun wireError(outcome: ScreenshotOutcome, expectedStatus: Int): ErrorResponse {
        val json = Json { encodeDefaults = true }
        val response = screenshotErrorResponse(json, outcome as ScreenshotOutcome.Error)
        assertEquals(expectedStatus, response.status)
        return json.decodeFromString<ErrorResponse>(response.body.decodeToString())
    }

    @Test
    fun transparentFramesFailBeforeCropDiffAndEncoding() = runTest {
        val backend = Backend(Frame(4160, 2176))
        val capture = ScreenshotCapture({ 34 }, backend)
        val tracker = ScreenDiffTracker()
        val refinement = ScreenshotRefinement(ScreenRegion(0, 0, 64, 64), "s", tracker)
        val blank = capture.captureInternal(null, "display", format = "jpeg", refinement = refinement)
        val error = wireError(blank, 500)
        assertEquals(-10, error.code)
        assertEquals("SCREENSHOT_TRANSPARENT_FRAME", error.errorCode)
        assertEquals(false, error.retryable)
        assertTrue(error.error.contains("检测到全透明空帧"))
        assertTrue(error.error.contains("--target pico shot --mode pico-xr --cleanup"))
        assertEquals(0, tracker.sessionCount)
        assertTrue(backend.crops.isEmpty())

        backend.frame = frame().apply { px.fill(0x00abcdef) }
        for (id in listOf(null, 7)) {
            val auto = capture.captureInternal(null, "auto", windowId = id)
            assertEquals(-10, wireError(auto, 500).code)
        }
        backend.windowResult = { RawCaptureResult.Err(5) }
        val fallback = wireError(capture.captureInternal(null, "auto", windowId = 7), 500)
        assertEquals(-10, fallback.code)
        assertTrue(fallback.error.contains("INVALID_WINDOW"))
        assertEquals(0, backend.encodes)
    }

    @Test
    fun faintLastPixelAndOpaqueBlackAreValidEvenWhenCropIsTransparent() = runTest {
        val backend = Backend(frame().apply { px[px.lastIndex] = 0x01000000 })
        val capture = ScreenshotCapture({ 33 }, backend)
        val crop = ScreenshotRefinement(zoom = ScreenRegion(0, 0, 64, 64))
        assertTrue(capture.captureInternal(null, "auto", refinement = crop) is ScreenshotOutcome.Success)
        backend.frame = opaqueFrame()
        assertTrue(capture.captureInternal(null, "display") is ScreenshotOutcome.Success)
        assertEquals(2, backend.encodes)
    }

    @Test
    fun strictWindowPreservesPlatformCodeAndHintWithoutCapturingDisplay() = runTest {
        val backend = Backend(frame())
        val cap = ScreenshotCapture({ 36 }, backend)
        for ((code, status, name) in listOf(
            Triple(1, 500, "INTERNAL_ERROR"),
            Triple(2, 403, "NO_ACCESSIBILITY_ACCESS"),
            Triple(3, 429, "INTERVAL_TIME_SHORT"),
            Triple(4, 400, "INVALID_DISPLAY"),
            Triple(5, 400, "INVALID_WINDOW"),
            Triple(97, 500, "ERROR_97"),
        )) {
            backend.windowResult = { cap.awaitScreenshot { it.onFailure(code) } }
            val error = wireError(cap.captureInternal(null, "window", windowId = 11), status)
            assertEquals(code, error.code)
            assertEquals("ERROR_TAKE_SCREENSHOT_$name", error.errorCode)
            assertTrue(error.error.contains("window(11)"))
            assertEquals(code == 1 || code == 3, error.retryable)
            if (code == 1) assertTrue(error.error.contains("--mode auto"))
            if (code == 3) assertTrue(error.error.contains("one retry"))
        }
        assertEquals(7, backend.windowCalls)
        assertEquals(0, backend.displayCalls)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun windowRateLimitBacksOffOnceAndRevalidatesTargetBeforeRetry() = runTest {
        val backend = Backend(frame())
        val cap = ScreenshotCapture({ 36 }, backend)
        val short = RawCaptureResult.Err(3)
        val checks = mutableListOf<String>()
        backend.windowResult = { if (backend.windowCalls == 1) short else RawCaptureResult.Ok(fakeBitmap()) }
        val retry = cap.captureInternal(null, "window", windowId = 4, afterCaptureCheck = {
            checks.add(it)
            GuardVerdict.Allow
        })
        assertEquals("window", (retry as ScreenshotOutcome.Success).payload.modeUsed)
        assertEquals(listOf("window", "window"), checks)
        assertEquals(450L, testScheduler.currentTime)
        backend.windowResult = { short }
        val blocked = cap.captureInternal(null, "auto", windowId = 4, afterCaptureCheck = {
            GuardVerdict.Deny("auth.password_field", "private detail")
        })
        val error = wireError(blocked, 403)
        assertEquals("auth.password_field", error.ruleId)
        assertFalse(error.error.contains("private detail"))
        assertEquals(3, backend.windowCalls)
        assertEquals(0, backend.displayCalls)
    }

    @Test
    fun autoFallbackReportsBothSourcesAndStopsOnPermissionsOrSecureWindows() = runTest {
        val backend = Backend(opaqueFrame())
        val cap = ScreenshotCapture({ 36 }, backend)
        var guardCalls = 0
        suspend fun auto(code: Int): ScreenshotOutcome {
            backend.windowResult = { RawCaptureResult.Err(code) }
            return cap.captureInternal(null, "auto", windowId = 9, beforeDisplayCapture = {
                guardCalls++
                GuardVerdict.Allow
            })
        }
        val frame = (auto(1) as ScreenshotOutcome.Success).payload
        assertEquals("display", frame.modeUsed)
        assertTrue(frame.fallbackNote!!.contains("ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR (code=1)"))
        backend.displayResults.add(RawCaptureResult.Err(4))
        val both = wireError(auto(5), 400)
        assertEquals(4, both.code)
        assertTrue(both.error.contains("INVALID_WINDOW (code=5)"))
        assertTrue(both.error.contains("INVALID_DISPLAY (code=4)"))
        assertEquals(2, wireError(auto(2), 403).code)
        val secure = wireError(auto(6), 403)
        assertEquals("SENSITIVE_SCREEN_BLOCKED", secure.errorCode)
        assertEquals(SensitiveScreenGuard.RULE_FLAG_SECURE, secure.ruleId)
        assertEquals(6, secure.screenshotCode)
        assertTrue(secure.error.contains("ERROR_TAKE_SCREENSHOT_SECURE_WINDOW"))
        assertFalse(secure.error.contains("--mode display"))
        assertEquals(false, secure.retryable)
        assertEquals(2, guardCalls)
        assertEquals(2, backend.displayCalls)
    }

    @Test
    fun localFailuresHaveDistinctCodesAndNeverExposeExceptionMessages() = runTest {
        val backend = Backend(opaqueFrame())
        val cap = ScreenshotCapture({ 36 }, backend)
        suspend fun capture() = cap.captureInternal(null, "auto", windowId = 7)
        backend.windowResult = { cap.awaitScreenshot { throw SecurityException("private detail") } }
        val denied = wireError(capture(), 403)
        assertEquals("SCREENSHOT_SECURITY_EXCEPTION", denied.errorCode)
        assertTrue(denied.error.contains("SecurityException"))
        assertFalse(denied.error.contains("private detail"))
        backend.windowResult = { throw IllegalStateException("private detail") }
        val call = wireError(capture(), 500)
        assertEquals("SCREENSHOT_REQUEST_FAILED", call.errorCode)
        assertFalse(call.error.contains("private detail"))
        // An unbacked Android result throws when its HardwareBuffer is accessed on the JVM.
        val unreadable = androidStub(AccessibilityService.ScreenshotResult::class.java)
        backend.windowResult = { cap.awaitScreenshot { it.onSuccess(unreadable) } }
        assertEquals("SCREENSHOT_BITMAP_FAILED", wireError(capture(), 500).errorCode)
        backend.windowResult = { RawCaptureResult.Ok(fakeBitmap()) }
        backend.encodeBytes = { throw IllegalArgumentException("private detail") }
        val encode = wireError(capture(), 500)
        assertEquals("SCREENSHOT_ENCODE_FAILED", encode.errorCode)
        assertFalse(encode.error.contains("private detail"))
        backend.encodeBytes = { byteArrayOf() }
        assertEquals("SCREENSHOT_ENCODE_FAILED", wireError(capture(), 500).errorCode)
        assertEquals(0, backend.displayCalls)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun apiGuardTimeoutAndCancellationAreDistinct() = runTest {
        val backend = Backend(frame())
        val old = ScreenshotCapture({ 33 }, backend)
        assertEquals("SCREENSHOT_UNSUPPORTED_API", wireError(old.captureInternal(null, "window", 12), 400).errorCode)
        val cap = ScreenshotCapture({ 36 }, backend)
        assertEquals("SCREENSHOT_WINDOW_REQUIRED", wireError(cap.captureInternal(null, "window"), 400).errorCode)
        assertEquals(0, backend.windowCalls)
        lateinit var late: AccessibilityService.TakeScreenshotCallback
        backend.windowResult = { cap.awaitScreenshot { late = it } }
        val timeout = wireError(cap.captureInternal(null, "window", 12), 504)
        assertEquals("SCREENSHOT_TIMEOUT", timeout.errorCode)
        assertEquals(-4, timeout.code)
        assertEquals(8_000L, testScheduler.currentTime)
        backend.windowResult = {
            cap.awaitScreenshot {
                late.onFailure(1)
                late.onSuccess(androidStub(AccessibilityService.ScreenshotResult::class.java))
                it.onFailure(5)
                it.onFailure(1)
            }
        }
        assertEquals(5, wireError(cap.captureInternal(null, "window", 12), 400).code)
        backend.windowResult = { throw CancellationException("stopped") }
        val cancelled = runCatching { cap.captureInternal(null, "auto", 12) }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
        assertEquals(0, backend.displayCalls)
    }
}
