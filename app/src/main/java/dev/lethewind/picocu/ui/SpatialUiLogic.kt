package dev.lethewind.picocu.ui

/**
 * Pure-Kotlin UI layout, privacy formatting, blocklist validation, and overlay geometry logic
 * so every interactive behavior is deterministically unit-testable on JVM.
 */
object SpatialUiLogic {

    const val DUAL_COLUMN_BREAKPOINT_DP: Int = 680
    const val DEFAULT_OWN_PACKAGE: String = "dev.lethewind.picocu"
    const val UNCONFIGURED_COPILOT_NOTICE: String = "随行助手未配置后端，请在控制台配置"

    private const val MAX_PATTERN_LENGTH = 128
    private val EXACT_PACKAGE_REGEX = Regex("^[a-z][a-z0-9_]*(\\.[a-z0-9_]+)+$")
    private val PREFIX_WILDCARD_REGEX = Regex("^[a-z][a-z0-9_]*(\\.[a-z0-9_]+)*\\.\\*$")

    enum class DashboardLayoutMode {
        SINGLE_COLUMN,
        DUAL_COLUMN,
    }

    enum class SnapEdge {
        LEFT,
        RIGHT,
    }

    data class BallSnapTarget(
        val edge: SnapEdge,
        val targetX: Int,
        val targetY: Int,
    )

    data class OverlayPosition(
        val x: Int,
        val y: Int,
    )

    sealed interface BlocklistValidation {
        data class Valid(val normalized: String) : BlocklistValidation
        data class Invalid(val reason: String) : BlocklistValidation
    }

    /**
     * Switches between rail + bento workspace (>= 680dp) and tab strip + single column (< 680dp).
     *
     * PICO OS sizes spatial windows at 2px per dp while the app runs at density 2.5, so the nominal
     * 980dp default window reports about 784dp here. The breakpoint has to sit below that.
     */
    fun resolveLayoutMode(screenWidthDp: Int): DashboardLayoutMode =
        if (screenWidthDp >= DUAL_COLUMN_BREAKPOINT_DP) {
            DashboardLayoutMode.DUAL_COLUMN
        } else {
            DashboardLayoutMode.SINGLE_COLUMN
        }

    /**
     * Masks Bearer tokens to first-4 / last-4 preview (e.g. `a1b2••••9f0e`).
     * Never exposes the full token or reveals raw characters of short strings.
     */
    fun maskTokenPreview(token: String?): String {
        val clean = token?.trim().orEmpty()
        if (clean.isEmpty()) return "未生成"
        if (clean.length <= 8) return "••••••"
        return "${clean.take(4)}••••${clean.takeLast(4)}"
    }

    /**
     * Formats private-network readiness without ever exposing raw LAN IP addresses on screen.
     */
    fun formatLanInterfaceSummary(privateInterfaceCount: Int): String =
        if (privateInterfaceCount <= 0) {
            "未检测到 RFC1918 私网接口"
        } else {
            "RFC1918 私网就绪（$privateInterfaceCount 个接口，地址已脱敏）"
        }

    /**
     * Validates a user-entered sensitive app blocklist entry.
     * Accepts exact Android package names (`com.example.bank`) or prefix wildcards (`com.bank.*`).
     */
    fun validateBlocklistPattern(
        raw: String?,
        ownPackage: String = DEFAULT_OWN_PACKAGE,
    ): BlocklistValidation {
        val clean = raw?.trim()?.lowercase().orEmpty()
        if (clean.isEmpty()) {
            return BlocklistValidation.Invalid("请输入应用包名或前缀（例如 com.bank.*）")
        }
        if (clean.length > MAX_PATTERN_LENGTH) {
            return BlocklistValidation.Invalid("包名规则过长（最多 $MAX_PATTERN_LENGTH 个字符）")
        }
        if (clean.any { it.isWhitespace() }) {
            return BlocklistValidation.Invalid("包名规则不能包含空格")
        }
        if (clean == ownPackage.lowercase()) {
            return BlocklistValidation.Invalid("PicoCU 自身窗口已内置保护，无需重复添加")
        }
        if (clean == "*" || clean == ".*") {
            return BlocklistValidation.Invalid("禁止使用全局通配符，请至少指定一级包名前缀")
        }
        val matchesExact = EXACT_PACKAGE_REGEX.matches(clean)
        val matchesPrefix = PREFIX_WILDCARD_REGEX.matches(clean)
        if (!matchesExact && !matchesPrefix) {
            return BlocklistValidation.Invalid("格式无效：仅支持包名（如 com.app.wallet）或前缀（如 com.app.*）")
        }
        return BlocklistValidation.Valid(clean)
    }

    fun formatBlocklistEntryType(pattern: String): String =
        if (pattern.trim().endsWith(".*")) "前缀通配" else "精确包名"

    fun sortBlocklist(packages: Collection<String>): List<String> =
        packages.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
            .distinct()
            .sorted()

    /**
     * Computes left/right edge-snap target for the floating copilot ball,
     * clamping Y inside safe vertical bounds.
     */
    fun computeSnapTarget(
        ballLeftX: Int,
        ballTopY: Int,
        screenWidthPx: Int,
        screenHeightPx: Int,
        ballSizePx: Int,
        edgeMarginPx: Int,
        topMarginPx: Int,
        bottomMarginPx: Int,
    ): BallSnapTarget {
        val safeWidth = screenWidthPx.coerceAtLeast(ballSizePx + edgeMarginPx * 2)
        val safeHeight = screenHeightPx.coerceAtLeast(ballSizePx + topMarginPx + bottomMarginPx)
        val centerX = ballLeftX + ballSizePx / 2
        val edge = if (centerX < safeWidth / 2) SnapEdge.LEFT else SnapEdge.RIGHT
        val targetX = when (edge) {
            SnapEdge.LEFT -> edgeMarginPx
            SnapEdge.RIGHT -> (safeWidth - ballSizePx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        }
        val maxY = (safeHeight - ballSizePx - bottomMarginPx).coerceAtLeast(topMarginPx)
        val targetY = ballTopY.coerceIn(topMarginPx, maxY)
        return BallSnapTarget(edge = edge, targetX = targetX, targetY = targetY)
    }

    /**
     * Re-clamps an existing floating ball position when screen resolution or orientation changes
     * so the orb never goes off-screen or overlaps top/bottom unsafe margins.
     */
    fun clampBallPositionOnResize(
        ballLeftX: Int,
        ballTopY: Int,
        newScreenWidthPx: Int,
        newScreenHeightPx: Int,
        ballSizePx: Int,
        edgeMarginPx: Int,
        topMarginPx: Int,
        bottomMarginPx: Int,
    ): OverlayPosition {
        val snap = computeSnapTarget(
            ballLeftX = ballLeftX,
            ballTopY = ballTopY,
            screenWidthPx = newScreenWidthPx,
            screenHeightPx = newScreenHeightPx,
            ballSizePx = ballSizePx,
            edgeMarginPx = edgeMarginPx,
            topMarginPx = topMarginPx,
            bottomMarginPx = bottomMarginPx,
        )
        return OverlayPosition(x = snap.targetX, y = snap.targetY)
    }

    /**
     * Places the expanded copilot quick menu cleanly beside the docked orb,
     * keeping it fully inside the viewport bounds.
     */
    fun computeMenuPosition(
        ballLeftX: Int,
        ballTopY: Int,
        ballSizePx: Int,
        menuWidthPx: Int,
        estimatedMenuHeightPx: Int,
        screenWidthPx: Int,
        screenHeightPx: Int,
        gapPx: Int,
        edgeMarginPx: Int,
        topMarginPx: Int,
    ): OverlayPosition {
        val isLeftSide = (ballLeftX + ballSizePx / 2) < (screenWidthPx / 2)
        val rawX = if (isLeftSide) {
            ballLeftX + ballSizePx + gapPx
        } else {
            ballLeftX - menuWidthPx - gapPx
        }
        val maxX = (screenWidthPx - menuWidthPx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        val clampedX = rawX.coerceIn(edgeMarginPx, maxX)

        val maxY = (screenHeightPx - estimatedMenuHeightPx - edgeMarginPx).coerceAtLeast(topMarginPx)
        val clampedY = ballTopY.coerceIn(topMarginPx, maxY)
        return OverlayPosition(x = clampedX, y = clampedY)
    }

    /** Greedy line packing; an item wider than [available] gets a line of its own. */
    fun packRows(widths: List<Int>, available: Int, gap: Int): List<IntRange> {
        if (widths.isEmpty()) return emptyList()
        val rows = mutableListOf<IntRange>()
        var start = 0
        var used = widths[0]
        for (i in 1 until widths.size) {
            if (used + gap + widths[i] <= available) {
                used += gap + widths[i]
            } else {
                rows += start until i
                start = i
                used = widths[i]
            }
        }
        rows += start until widths.size
        return rows
    }

    /**
     * Widens one packed line to exactly [available]: equal widths when every item fits its share,
     * otherwise natural widths plus an even split of the slack, so no label is squeezed.
     */
    fun stretchRow(widths: List<Int>, available: Int, gap: Int): List<Int> {
        if (widths.isEmpty()) return emptyList()
        val usable = (available - gap * (widths.size - 1)).coerceAtLeast(0)
        val share = usable / widths.size
        val base = if (widths.all { it <= share }) List(widths.size) { share } else {
            val extra = ((usable - widths.sum()) / widths.size).coerceAtLeast(0)
            widths.map { it + extra }
        }
        val remainder = (usable - base.sum()).coerceAtLeast(0)
        return base.mapIndexed { i, w -> if (i == base.lastIndex) minOf(w + remainder, usable) else w }
    }

    private val PRIVATE_IPV4_REGEX = Regex(
        "(?<![\\d.])(?:10(?:\\.\\d{1,3}){3}|192\\.168(?:\\.\\d{1,3}){2}|" +
            "172\\.(?:1[6-9]|2\\d|3[01])(?:\\.\\d{1,3}){2}|169\\.254(?:\\.\\d{1,3}){2})(?![\\d]|\\.\\d)",
    )
    private val PRIVATE_IPV6_REGEX = Regex("(?i)(?<![0-9a-f:])f(?:[cd][0-9a-f]{2}|e[89ab][0-9a-f]):[0-9a-f:]+")

    /** Replaces private-network addresses in any text about to be shown on screen. */
    fun redactPrivateHosts(text: String): String =
        text.replace(PRIVATE_IPV4_REGEX, "内网地址").replace(PRIVATE_IPV6_REGEX, "内网地址")

    fun containsPrivateHost(text: String): Boolean =
        PRIVATE_IPV4_REGEX.containsMatchIn(text) || PRIVATE_IPV6_REGEX.containsMatchIn(text)
}
