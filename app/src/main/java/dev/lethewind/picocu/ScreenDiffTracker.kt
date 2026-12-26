package dev.lethewind.picocu

/** Pixel rectangle `x,y,w,h` in captured-bitmap coordinates. */
data class ScreenRegion(val x: Int, val y: Int, val width: Int, val height: Int) {
    val headerValue: String get() = "$x,$y,$width,$height"

    fun fitsWithin(fullWidth: Int, fullHeight: Int): Boolean =
        x >= 0 && y >= 0 && width > 0 && height > 0 &&
            x.toLong() + width <= fullWidth && y.toLong() + height <= fullHeight

    companion object {
        const val MIN_SIDE = 16
        const val MAX_SIDE = 4096

        /** Parses a `zoom=x,y,w,h` value; null when malformed, negative, or outside the size limits. */
        fun parse(raw: String): ScreenRegion? {
            val parts = raw.split(',')
            if (parts.size != 4) return null
            val v = parts.map { it.trim().toIntOrNull() ?: return null }
            if (v[0] < 0 || v[1] < 0) return null
            if (v[2] !in MIN_SIDE..MAX_SIDE || v[3] !in MIN_SIDE..MAX_SIDE) return null
            return ScreenRegion(v[0], v[1], v[2], v[3])
        }
    }
}

/** Row-wise ARGB access so hashing never needs a full-frame pixel copy in memory. */
interface PixelSource {
    val width: Int
    val height: Int

    /** Fills [out] row-major with [rows] rows of [columns] pixels starting at ([x], [y]). */
    fun readPixels(x: Int, y: Int, columns: Int, rows: Int, out: IntArray)
}

/**
 * Per-session 64x64 tile diff for `GET /v1/screenshot?diff=true&session=<id>`.
 *
 * Caching is two-phase on purpose: [analyze] only compares and returns a [PendingFrame]; nothing is
 * remembered until [commit], which the caller invokes after EVERY sensitive-screen check (pre, post and
 * the ActionGate re-check) has passed. A blocked frame therefore never reaches the cache.
 *
 * Only hashes are kept: one frame per session, at most [maxSessions] sessions (LRU).
 */
class ScreenDiffTracker(private val maxSessions: Int = DEFAULT_MAX_SESSIONS) {

    class PendingFrame internal constructor(
        internal val sequence: Long,
        internal val session: String,
        internal val scope: String,
        internal val area: ScreenRegion,
        internal val tileHashes: LongArray,
        internal val frameHash: Long,
    )

    sealed interface Change {
        data object Unchanged : Change
        data object Full : Change

        /** Bounding box of dirty tiles, in full-bitmap coordinates. */
        data class Roi(val bounds: ScreenRegion) : Change
    }

    data class Analysis(val change: Change, val pending: PendingFrame)

    private var nextSequence = 0L
    private val sessions = LinkedHashMap<String, PendingFrame>(16, 0.75f, true)

    val sessionCount: Int
        @Synchronized get() = sessions.size

    @Synchronized
    fun hasSession(session: String): Boolean = session in sessions.keys

    /**
     * Compares [area] of [source] with the last frame committed for [session]. A different [scope]
     * (capture mode / window / display) or a different area is never comparable and yields [Change.Full].
     */
    fun analyze(session: String, scope: String, source: PixelSource, area: ScreenRegion): Analysis {
        require(area.fitsWithin(source.width, source.height)) { "Diff area outside bitmap" }
        val hashes = hashTiles(source, area)
        val frameHash = hashes.fold(FNV_OFFSET) { acc, h -> mix(acc, h) }
        val previous: PendingFrame?
        val pending: PendingFrame
        synchronized(this) {
            previous = sessions[session]
            pending = PendingFrame(++nextSequence, session, scope, area, hashes, frameHash)
        }
        return Analysis(compare(previous, pending), pending)
    }

    /** Makes [frame] the session baseline, unless a newer frame has been committed meanwhile. */
    @Synchronized
    fun commit(frame: PendingFrame) {
        val existing = sessions[frame.session]
        if (existing != null && existing.sequence > frame.sequence) return
        sessions[frame.session] = frame
        while (sessions.size > maxSessions.coerceAtLeast(1)) {
            sessions.remove(sessions.keys.first())
        }
    }

    @Synchronized
    fun clear() = sessions.clear()

    private fun compare(previous: PendingFrame?, current: PendingFrame): Change {
        if (previous == null || previous.scope != current.scope || previous.area != current.area) return Change.Full
        if (previous.frameHash == current.frameHash && previous.tileHashes.contentEquals(current.tileHashes)) {
            return Change.Unchanged
        }
        val area = current.area
        val columns = tileCount(area.width)
        var dirtyArea = 0L
        var left = Int.MAX_VALUE
        var top = Int.MAX_VALUE
        var right = 0
        var bottom = 0
        for (i in current.tileHashes.indices) {
            if (current.tileHashes[i] == previous.tileHashes[i]) continue
            val tx = (i % columns) * TILE_SIZE
            val ty = (i / columns) * TILE_SIZE
            val tr = minOf(tx + TILE_SIZE, area.width)
            val tb = minOf(ty + TILE_SIZE, area.height)
            dirtyArea += (tr - tx).toLong() * (tb - ty)
            left = minOf(left, tx)
            top = minOf(top, ty)
            right = maxOf(right, tr)
            bottom = maxOf(bottom, tb)
        }
        val total = area.width.toLong() * area.height
        val coversEverything = left == 0 && top == 0 && right == area.width && bottom == area.height
        if (dirtyArea * 100 > total * MAX_DIRTY_PERCENT || coversEverything) return Change.Full
        return Change.Roi(ScreenRegion(area.x + left, area.y + top, right - left, bottom - top))
    }

    private fun hashTiles(source: PixelSource, area: ScreenRegion): LongArray {
        val columns = tileCount(area.width)
        val rows = tileCount(area.height)
        val hashes = LongArray(columns * rows) { FNV_OFFSET }
        val strip = IntArray(area.width * minOf(TILE_SIZE, area.height))
        for (row in 0 until rows) {
            val y = row * TILE_SIZE
            val stripRows = minOf(TILE_SIZE, area.height - y)
            source.readPixels(area.x, area.y + y, area.width, stripRows, strip)
            for (py in 0 until stripRows) {
                val offset = py * area.width
                for (col in 0 until columns) {
                    val start = col * TILE_SIZE
                    val end = minOf(start + TILE_SIZE, area.width)
                    var h = hashes[row * columns + col]
                    for (px in start until end) h = mix(h, strip[offset + px].toLong())
                    hashes[row * columns + col] = h
                }
            }
        }
        return hashes
    }

    companion object {
        const val TILE_SIZE = 64
        const val DEFAULT_MAX_SESSIONS = 8
        const val MAX_DIRTY_PERCENT = 40
        private const val FNV_OFFSET = -0x340d631b7bdddcdbL
        private val SESSION_REGEX = Regex("^[A-Za-z0-9._:-]{1,64}$")

        fun isValidSession(session: String?): Boolean = session != null && SESSION_REGEX.matches(session)

        private fun tileCount(size: Int): Int = (size + TILE_SIZE - 1) / TILE_SIZE

        private fun mix(hash: Long, value: Long): Long {
            val h = (hash xor value) * 0x100000001b3L
            return h xor (h ushr 32)
        }
    }
}
