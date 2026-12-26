package dev.lethewind.picocu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import kotlin.random.Random

/** Seeded property tests: failures reproduce exactly, and the failing input is in the message. */
class GuardAndRedactionPropertyTest {
    private val rnd = Random(20261225)
    private val guard = SensitiveScreenGuard()
    private val invisible = listOf('\u200B', '\u200C', '\u200D', '\u2060', '\uFEFF', '\u00AD', '\u202E', '\uFE0F')
    private val lookAlikes = mapOf( // Cyrillic
        'a' to '\u0430', 'c' to '\u0441', 'e' to '\u0435', 'o' to '\u043E', 'p' to '\u0440', 'x' to '\u0445', 'y' to '\u0443',
    )

    private fun <T> pick(xs: List<T>): T = xs[rnd.nextInt(xs.size)]
    private fun word(min: Int, max: Int, alphabet: String = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"): String =
        String(CharArray(rnd.nextInt(min, max + 1)) { alphabet[rnd.nextInt(alphabet.length)] })

    private fun obfuscate(s: String): String = buildString {
        for (ch in s) {
            append(
                when (rnd.nextInt(5)) {
                    0 -> if (ch.code in 0x21..0x7E) (ch.code + 0xFEE0).toChar() else ch
                    1 -> lookAlikes[ch] ?: ch
                    2 -> ch.uppercaseChar()
                    else -> ch
                },
            )
            if (rnd.nextInt(3) == 0) append(pick(invisible))
        }
    }

    private fun noise(): NodeFacts = NodeFacts(BoundsDto(0, 0, 10, 10), text = pick(listOf("首页", "Settings", "🎮 游戏", "视频", word(0, 12))))

    private fun window(id: Int, nodes: List<NodeFacts>) =
        WindowFacts(windowId = id, packageName = "com.example.app$id", layer = id, bounds = BoundsDto(0, 0, 1000, 1000), nodes = nodes)

    @Test
    fun obfuscatedSensitiveWindowIsAlwaysDetectedAtAnyDepthInTheStack() {
        val payments = listOf("支付密码", "确认付款", "收银台", "cvv", "payment password", "card security code", "enter pin")
        val otps = listOf("验证码", "sms_code", "verification code", "otp")
        repeat(3_000) { round ->
            val isPayment = rnd.nextBoolean()
            val secret = obfuscate(pick(if (isPayment) payments else otps))
            val padded = word(0, 5) + " " + secret + " " + word(0, 5)
            val sensitive = if (isPayment) {
                when (rnd.nextInt(3)) {
                    0 -> NodeFacts(BoundsDto(0, 0, 1, 1), text = padded)
                    1 -> NodeFacts(BoundsDto(0, 0, 1, 1), contentDescription = padded)
                    else -> NodeFacts(BoundsDto(0, 0, 1, 1), hint = padded)
                }
            } else {
                NodeFacts(BoundsDto(0, 0, 1, 1), editable = true, hint = padded)
            }
            val count = rnd.nextInt(1, 6)
            val at = rnd.nextInt(count)
            val windows = List(count) { i ->
                val nodes = MutableList(rnd.nextInt(0, 20)) { noise() }
                if (i == at) nodes.add(rnd.nextInt(nodes.size + 1), sensitive)
                window(i + 1, nodes)
            }
            val why = "round=$round text=$padded"
            val shot = guard.evaluate(GuardRequest(GuardOperation.SCREENSHOT_DISPLAY, targetDisplayId = 0), windows, DeviceFacts())
            assertTrue(why, shot.isDenied)
            val click = guard.evaluate(GuardRequest(GuardOperation.CLICK, targetWindowId = at + 1), windows, DeviceFacts())
            assertTrue(why, click.isDenied)
            assertTrue(why, guard.evaluateWindowsForRead(windows, DeviceFacts())[at + 1] !is GuardVerdict.Allow)
        }
    }

    @Test
    fun plainWindowsAreNotBlocked() {
        repeat(500) {
            val nodes = List(10) { NodeFacts(BoundsDto(0, 0, 1, 1), text = pick(listOf("首页", "视频", "播放", "收藏 ❤️", "Ｈｅｌｌｏ", "付款方式"))) }
            assertFalse(guard.evaluate(GuardRequest(GuardOperation.CLICK), listOf(window(1, nodes)), DeviceFacts()).isDenied)
        }
    }

    private val keywords = listOf("token", "password", "secret", "key", "cookie", "auth")

    private fun compoundKey(): String {
        val prefix = List(rnd.nextInt(0, 4)) { word(1, 6) + pick(listOf("_", "-", "")) }.joinToString("")
        val key = pick(keywords)
        return prefix + if (rnd.nextBoolean()) key else key.uppercase()
    }

    @Test
    fun compoundKeySecretsNeverSurviveTextRedaction() {
        repeat(6_000) { round ->
            val secret = "Zz9" + word(8, 24)
            var key = compoundKey()
            if (rnd.nextInt(4) == 0) key = obfuscate(key)
            val pair = when (rnd.nextInt(9)) {
                0 -> "$key=$secret"
                1 -> "$key: $secret"
                2 -> "\"$key\":\"$secret\""
                3 -> "'$key' : '$secret'"
                4 -> "\\\"$key\\\":\\\"$secret\\\""
                5 -> "$key=\"it's \\\"quoted\\\" $secret\""
                6 -> "\"$key\":[\"a\",\"$secret\"]"
                7 -> "\"$key\":\"$secret" // cut off mid-value
                else -> "$key：$secret"
            }
            val input = pick(listOf("", "日志 ", "GET /a?x=1&", "{\"n\":1,", "用户")) + pair + pick(listOf("", if (pair.endsWith(secret)) "\nnext" else ", tail"))
            val out = DiagnosticsRedactor.redactString(input)
            assertFalse("round=$round in=$input out=$out", out.contains(secret))
            assertEquals("idempotent: $input", out, DiagnosticsRedactor.redactString(out))
        }
    }

    @Test
    fun namedExamplesAreRedactedAndBenignTextIsKept() {
        for (k in listOf("user_token", "db_password", "auth-secret", "x_api_key", "session-cookie", "proxy_auth")) {
            for (text in listOf("$k=S3cr3tValue", "\"$k\": \"S3cr3tValue\"", "$k='S3cr3tValue'")) {
                assertFalse(text, DiagnosticsRedactor.redactString(text).contains("S3cr3tValue"))
            }
        }
        assertFalse(DiagnosticsRedactor.redactString("Authorization: Digest S3cr3tValue").contains("S3cr3tValue"))
        val benign = "author: Bob, tokenize ok, keyboard=on, count=3 错误码 500，播放失败"
        assertEquals(benign, DiagnosticsRedactor.redactString(benign))
    }

    @Test
    fun arbitraryGarbageNeverCrashesAndTruncationIsAlwaysValidUtf8() {
        val alphabet = "ab\"'\\{}[]:=,;& \n\r\u200B：Ａключ密🎮\uD83C\uDFAE\uD83Dtokenkey"
        repeat(3_000) {
            val s = word(0, 80, alphabet)
            DiagnosticsRedactor.redactString(s)
            MatchText.fold(s)
            guard.evaluate(GuardRequest(GuardOperation.CLICK), listOf(window(1, listOf(NodeFacts(BoundsDto(0, 0, 0, 0), text = s)))), DeviceFacts())

            val clean = List(rnd.nextInt(0, 30)) { pick(listOf("a", "é", "测", "🎮")) }.joinToString("")
            val max = rnd.nextInt(0, 60)
            val cut = DiagnosticsRedactor.truncateUtf8(clean, max)
            assertTrue(cut.toByteArray(StandardCharsets.UTF_8).size <= max)
            assertTrue(clean.startsWith(cut))
            assertFalse(cut.isNotEmpty() && cut.last().isHighSurrogate())
        }
    }

    @Test
    fun redactionStaysLinearOnHugeHostileInput() {
        val n = 512 * 1024
        val inputs = listOf(
            "a".repeat(n), "密".repeat(n), "token ".repeat(n / 6), "key=\"" + "\\\"".repeat(n / 2), "key=" + "[".repeat(n), "a-_".repeat(n / 3),
        )
        val t0 = System.nanoTime()
        for (s in inputs) DiagnosticsRedactor.redactString(s)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("took ${ms}ms", ms < 10_000)
    }

    @Test
    fun truncatedWindowWithEditableFieldFailsClosed() {
        val facts = window(1, listOf(NodeFacts(BoundsDto(0, 0, 1, 1), editable = true))).copy(truncated = true)
        assertTrue(guard.evaluate(GuardRequest(GuardOperation.SCREENSHOT_WINDOW, targetWindowId = 1), listOf(facts), DeviceFacts()).isDenied)
    }
}
