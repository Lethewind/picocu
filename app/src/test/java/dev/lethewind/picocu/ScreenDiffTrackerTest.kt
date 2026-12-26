package dev.lethewind.picocu

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import kotlinx.coroutines.runBlocking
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

    private fun fakeBitmap(): Bitmap {
        val cls = Class.forName("sun.misc.Unsafe")
        val unsafe = cls.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return cls.getMethod("allocateInstance", Class::class.java).invoke(unsafe, Bitmap::class.java) as Bitmap
    }

    private inner class Backend(var frame: Frame) : ScreenshotCaptureBackend {
        var crops = ArrayList<ScreenRegion>()
        var encodes = 0
        var displayResults = ArrayDeque<RawCaptureResult>()
        var displayCalls = 0
        override suspend fun captureWindow(service: AccessibilityService?, windowId: Int) = RawCaptureResult.Ok(fakeBitmap())
        override suspend fun captureDisplay(service: AccessibilityService?, displayId: Int): RawCaptureResult {
            displayCalls++
            return displayResults.removeFirstOrNull() ?: RawCaptureResult.Ok(fakeBitmap())
        }

        override fun encode(bitmap: Bitmap, format: String, quality: Int, maxWidth: Int?): Triple<ByteArray, String, Pair<Int, Int>> {
            encodes++
            return Triple(byteArrayOf(1), "image/png", 1 to 1)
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
        val backend = Backend(frame()).apply { displayResults.add(short) }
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
}
