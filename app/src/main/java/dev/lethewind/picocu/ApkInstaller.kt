package dev.lethewind.picocu

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight descriptor of a candidate button node extracted directly from
 * AccessibilityNodeInfo during installer auto-confirm (never touching UiTreeExtractor).
 */
data class InstallerButtonCandidate(
    val index: Int,
    val packageName: String?,
    val shortClass: String?,
    val viewId: String?,
    val text: String?,
    val contentDescription: String?,
    val clickable: Boolean,
    val enabled: Boolean,
    val visible: Boolean,
    /** [index] of the parent node in the same traversal, or null for the window root. */
    val parentIndex: Int? = null,
)

sealed class SigningPolicyResult {
    data object Allowed : SigningPolicyResult()
    data class Rejected(val errorCode: String, val message: String) : SigningPolicyResult()
}

/**
 * Pure-Kotlin guardrails & button-matching rules for wireless APK installation.
 * Separated for direct JVM unit testing.
 */
object InstallGuard {
    const val AUTO_CONFIRM_PACKAGE_PREFIX = "dev.lethewind."
    const val AUTO_CONFIRM_TIMEOUT_MS = 20_000L

    internal fun matchesInstallCallback(
        expectedAction: String,
        expectedSession: Int,
        action: String?,
        session: Int,
    ): Boolean = action == expectedAction && session == expectedSession

    private val VALID_PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

    /**
     * Explicit exact whitelist of known system package installer apps.
     * Permission controllers and arbitrary packages containing "installer" are strictly forbidden.
     */
    private val KNOWN_INSTALLER_PACKAGES = setOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.miui.packageinstaller",
        "com.pico.packageinstaller",
        "com.picoxr.packageinstaller",
        "com.bytedance.pico.packageinstaller",
    )

    /**
     * Only explicit install / update confirmation button labels are accepted.
     * Generic labels like "允许", "allow", "确定", "ok", "继续", "continue" are rejected.
     */
    private val CONFIRM_LABELS_EXACT = setOf(
        // Chinese
        "安装",
        "更新",
        "继续安装",
        "仍然安装",
        // English (compared lowercased)
        "install",
        "update",
        "install anyway",
    )

    private val REJECT_LABELS = setOf(
        "取消",
        "拒绝",
        "不允许",
        "关闭",
        "卸载",
        "cancel",
        "deny",
        "don't allow",
        "close",
        "uninstall",
    )

    /** How many ancestors a non-clickable confirm label may climb to reach its clickable container. */
    const val MAX_CONTAINER_HOPS = 3

    /**
     * Any of these anywhere inside a clickable container disqualifies it as a confirm button
     * (it then wraps a whole dialog / button row, or a permission grant, rather than one button).
     */
    private val UNSAFE_CONTAINER_KEYWORDS = setOf(
        "取消", "拒绝", "允许", "禁止", "关闭", "卸载", "删除", "授权", "权限", "未知来源", "未知应用",
        "cancel", "deny", "allow", "close", "uninstall", "remove", "delete", "permission", "grant", "unknown",
    )

    private val UNINSTALL_KEYWORDS = setOf(
        "卸载",
        "删除应用",
        "uninstall",
        "remove app",
    )

    /**
     * Strict whitelist guardrail: autoConfirm (and fresh installs) are ONLY permitted
     * for packages strictly under the `dev.lethewind.` namespace.
     */
    fun isAutoConfirmAllowed(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (!packageName.startsWith(AUTO_CONFIRM_PACKAGE_PREFIX)) return false
        if (packageName.length <= AUTO_CONFIRM_PACKAGE_PREFIX.length) return false
        return VALID_PACKAGE_REGEX.matches(packageName)
    }

    /**
     * Strict exact whitelist match only; never matches permissioncontroller or fuzzy substrings.
     */
    fun isKnownInstallerPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName.trim().lowercase() in KNOWN_INSTALLER_PACKAGES
    }

    fun isConfirmButtonLabel(label: String?): Boolean {
        if (label.isNullOrBlank()) return false
        val normalized = label.trim().lowercase()
        if (normalized in REJECT_LABELS) return false
        return normalized in CONFIRM_LABELS_EXACT
    }

    /**
     * Returns true if any text in the dialog indicates an uninstall / removal prompt.
     */
    fun isUninstallDialog(windowTexts: Collection<String>): Boolean {
        for (raw in windowTexts) {
            val lower = raw.lowercase()
            for (kw in UNINSTALL_KEYWORDS) {
                if (lower.contains(kw)) return true
            }
        }
        return false
    }

    /**
     * Verifies that the installer dialog text explicitly references the target APK's
     * appLabel or packageName for the current install session.
     */
    fun matchesTargetApp(
        windowTexts: Collection<String>,
        targetPackageName: String,
        targetAppLabel: String?,
    ): Boolean {
        if (!isAutoConfirmAllowed(targetPackageName)) return false
        val cleanPkg = targetPackageName.trim()
        val cleanLabel = targetAppLabel?.trim()?.takeIf { it.length >= 2 }
        for (raw in windowTexts) {
            if (raw.contains(cleanPkg, ignoreCase = true)) return true
            if (cleanLabel != null && raw.contains(cleanLabel, ignoreCase = true)) return true
        }
        return false
    }

    /**
     * Enforces signing-certificate binding:
     * - If the target package is already installed, the archive's signing certificate SHA-256 set
     *   MUST exactly match the installed package's signing certificate SHA-256 set.
     * - If it is a fresh install (not yet installed), the package MUST belong to `dev.lethewind.*`.
     */
    fun verifySigningPolicy(
        packageName: String,
        installedCertSha256s: Set<String>?,
        archiveCertSha256s: Set<String>,
    ): SigningPolicyResult {
        val normArchive = archiveCertSha256s.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        if (normArchive.isEmpty()) {
            return SigningPolicyResult.Rejected(
                "APK_SIGNATURE_MISSING",
                "Uploaded APK has no readable signing certificates",
            )
        }
        if (installedCertSha256s != null) {
            val normInstalled = installedCertSha256s.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
            if (normInstalled.isEmpty() || normInstalled != normArchive) {
                return SigningPolicyResult.Rejected(
                    "SIGNATURE_MISMATCH",
                    "APK signing certificate SHA-256 does not match currently installed package '$packageName'",
                )
            }
            return SigningPolicyResult.Allowed
        }
        if (!isAutoConfirmAllowed(packageName)) {
            return SigningPolicyResult.Rejected(
                "INSTALL_PACKAGE_NOT_ALLOWED",
                "Fresh installation is strictly restricted to packages starting with '$AUTO_CONFIRM_PACKAGE_PREFIX'",
            )
        }
        return SigningPolicyResult.Allowed
    }

    /**
     * Finds a valid install/update button candidate in a verified system installer dialog:
     * 1. Target package must be in the `dev.lethewind.*` whitelist.
     * 2. Window & button package must be in exact `KNOWN_INSTALLER_PACKAGES`.
     * 3. Dialog must NOT contain any uninstall keywords.
     * 4. Dialog text must mention the target APK's `appLabel` or `packageName`.
     * 5. Button must be enabled, visible, actionable, and carry an explicit install/update label.
     * 6. A label that is not clickable itself (PICO OS 6.4: `View(clickable) > TextView("安装")`)
     *    resolves to its nearest clickable ancestor within [MAX_CONTAINER_HOPS], if that is safe.
     */
    fun findConfirmCandidate(
        windowPackageName: String?,
        windowTexts: List<String>,
        candidates: List<InstallerButtonCandidate>,
        targetPackageName: String,
        targetAppLabel: String?,
    ): InstallerButtonCandidate? {
        if (!isAutoConfirmAllowed(targetPackageName)) return null
        if (windowPackageName != null && !isKnownInstallerPackage(windowPackageName)) return null
        if (isUninstallDialog(windowTexts)) return null
        if (!matchesTargetApp(windowTexts, targetPackageName, targetAppLabel)) return null

        for (node in candidates) {
            if (!node.enabled || !node.visible) continue
            if (!isKnownInstallerPackage(node.packageName)) continue
            if (!isConfirmButtonLabel(node.text) && !isConfirmButtonLabel(node.contentDescription)) continue
            if (hasUnsafeContainerText(node)) continue
            if (node.clickable) return node
            when (val container = resolveClickableContainer(node, candidates)) {
                is ContainerResolution.Safe -> return container.node
                ContainerResolution.Unsafe -> continue
                ContainerResolution.None -> {
                    // Native dialog buttons that report clickable=false but still accept ACTION_CLICK
                    val isNativeButton = node.shortClass?.equals("Button", ignoreCase = true) == true ||
                        node.viewId?.endsWith("button1") == true
                    if (isNativeButton) return node
                }
            }
        }
        return null
    }

    private sealed interface ContainerResolution {
        data class Safe(val node: InstallerButtonCandidate) : ContainerResolution
        data object Unsafe : ContainerResolution
        data object None : ContainerResolution
    }

    private fun hasUnsafeContainerText(node: InstallerButtonCandidate): Boolean =
        listOfNotNull(node.text, node.contentDescription).any { raw ->
            val folded = MatchText.fold(raw)
            UNSAFE_CONTAINER_KEYWORDS.any { folded.contains(it) }
        }

    /**
     * Only the NEAREST clickable ancestor is considered: climbing past a rejected or disabled one
     * would click something larger than the button carrying the label.
     */
    private fun resolveClickableContainer(
        label: InstallerButtonCandidate,
        candidates: List<InstallerButtonCandidate>,
    ): ContainerResolution {
        val byIndex = candidates.associateBy { it.index }
        var current = label
        repeat(MAX_CONTAINER_HOPS) {
            val parent = current.parentIndex?.let { byIndex[it] } ?: return ContainerResolution.None
            if (parent.packageName != label.packageName) return ContainerResolution.Unsafe
            if (parent.clickable) {
                if (!parent.enabled || !parent.visible) return ContainerResolution.Unsafe
                val unsafe = candidates.any { isSelfOrDescendant(it, parent.index, byIndex) && hasUnsafeContainerText(it) }
                return if (unsafe) ContainerResolution.Unsafe else ContainerResolution.Safe(parent)
            }
            current = parent
        }
        return ContainerResolution.None
    }

    private fun isSelfOrDescendant(
        node: InstallerButtonCandidate,
        ancestorIndex: Int,
        byIndex: Map<Int, InstallerButtonCandidate>,
    ): Boolean {
        var current: InstallerButtonCandidate? = node
        var guard = byIndex.size
        while (current != null && guard-- >= 0) {
            if (current.index == ancestorIndex) return true
            current = current.parentIndex?.let { byIndex[it] }
        }
        return false
    }

    /**
     * Pure-Kotlin helper that abandons a list of stale PackageInstaller session IDs,
     * isolating per-session errors so one bad session never stops cleanup of the rest.
     */
    fun abandonStaleSessionIds(
        sessionIds: Collection<Int>,
        abandon: (Int) -> Unit,
    ): Int {
        var abandoned = 0
        for (id in sessionIds) {
            val ok = runCatching {
                abandon(id)
                true
            }.getOrDefault(false)
            if (ok) abandoned++
        }
        return abandoned
    }
}

/**
 * Handles wireless APK inspection, PackageInstaller session streaming, and optional
 * AccessibilityService auto-confirmation for whitelisted `dev.lethewind.*` packages.
 *
 * Security & concurrency guarantees:
 * - Only one installation session may execute at a time (concurrent callers receive 409 Conflict).
 * - Signing certificate SHA-256 is verified against installed package (or dev.lethewind.* for fresh install).
 * - Auto-confirm traverses AccessibilityNodeInfo directly and invokes performAction(ACTION_CLICK)
 *   without touching UiTreeExtractor's global @ref table or falling back to coordinate taps.
 * - Any timeout, write failure, cancellation, or error abandons the PackageInstaller session.
 */
class ApkInstaller(
    private val service: PicoAccessibilityService,
) {
    private val installInProgress = AtomicBoolean(false)

    /**
     * Abandons any leftover PackageInstaller sessions owned by PicoCU from previous runs/crashes.
     */
    fun abandonStaleSessions(): Int {
        return runCatching {
            val installer = service.packageManager.packageInstaller
            val sessionIds = installer.mySessions.map { it.sessionId }
            val count = InstallGuard.abandonStaleSessionIds(sessionIds) { id ->
                installer.abandonSession(id)
            }
            if (count > 0) {
                Log.i(TAG, "Abandoned $count stale PackageInstaller session(s) on startup")
            }
            count
        }.getOrDefault(0)
    }

    private data class SessionOutcome(
        val status: Int,
        val message: String?,
    )

    suspend fun installApk(
        apkFile: File,
        sha256: String?,
        sizeBytes: Long,
        expectedPkg: String?,
        autoConfirm: Boolean,
        timeoutSec: Int = 45,
    ): Pair<Int, InstallResponse> {
        val start = System.currentTimeMillis()
        if (!installInProgress.compareAndSet(false, true)) {
            if (apkFile.exists()) {
                runCatching { apkFile.delete() }
            }
            return 409 to InstallResponse(
                ok = false,
                sha256 = sha256,
                sizeBytes = sizeBytes,
                errorCode = "INSTALL_IN_PROGRESS",
                error = "Another APK installation session is already in progress",
                durationMs = System.currentTimeMillis() - start,
            )
        }

        try {
            if (!apkFile.exists() || sizeBytes <= 0L) {
                return 400 to InstallResponse(
                    ok = false,
                    sha256 = sha256,
                    sizeBytes = sizeBytes,
                    errorCode = "EMPTY_APK",
                    error = "Uploaded APK file is missing or empty",
                    durationMs = System.currentTimeMillis() - start,
                )
            }

            val pm = service.packageManager
            val archiveInfo = getPackageArchiveInfoCompat(pm, apkFile.absolutePath, includeSignatures = true)
                ?: return 400 to InstallResponse(
                    ok = false,
                    sha256 = sha256,
                    sizeBytes = sizeBytes,
                    errorCode = "INVALID_APK",
                    error = "Failed to parse APK archive metadata",
                    durationMs = System.currentTimeMillis() - start,
                )

            val archivePkg = archiveInfo.packageName
            val archiveVerName = archiveInfo.versionName
            val archiveVerCode = archiveInfo.longVersionCode
            val archiveAppLabel = resolveArchiveLabel(pm, archiveInfo, apkFile.absolutePath)

            if (!expectedPkg.isNullOrBlank() && expectedPkg != archivePkg) {
                return 400 to InstallResponse(
                    ok = false,
                    packageName = archivePkg,
                    archiveVersionName = archiveVerName,
                    archiveVersionCode = archiveVerCode,
                    sha256 = sha256,
                    sizeBytes = sizeBytes,
                    errorCode = "PACKAGE_MISMATCH",
                    error = "APK package '$archivePkg' does not match expectedPkg '$expectedPkg'",
                    durationMs = System.currentTimeMillis() - start,
                )
            }

            if (!pm.canRequestPackageInstalls()) {
                return 403 to InstallResponse(
                    ok = false,
                    packageName = archivePkg,
                    archiveVersionName = archiveVerName,
                    archiveVersionCode = archiveVerCode,
                    sha256 = sha256,
                    sizeBytes = sizeBytes,
                    errorCode = "INSTALL_PERMISSION_REQUIRED",
                    error = "Permission REQUEST_INSTALL_PACKAGES is not granted; enable 'Install unknown apps' for PicoCU",
                    durationMs = System.currentTimeMillis() - start,
                )
            }

            val existingInfo = getPackageInfoCompat(pm, archivePkg, includeSignatures = true)
            val archiveCerts = extractSigningCertSha256s(archiveInfo)
            val installedCerts = existingInfo?.let { extractSigningCertSha256s(it) }
            when (val sigResult = InstallGuard.verifySigningPolicy(archivePkg, installedCerts, archiveCerts)) {
                is SigningPolicyResult.Rejected -> {
                    return 403 to InstallResponse(
                        ok = false,
                        packageName = archivePkg,
                        archiveVersionName = archiveVerName,
                        archiveVersionCode = archiveVerCode,
                        sha256 = sha256,
                        sizeBytes = sizeBytes,
                        autoConfirmRequested = autoConfirm,
                        errorCode = sigResult.errorCode,
                        error = sigResult.message,
                        durationMs = System.currentTimeMillis() - start,
                    )
                }
                SigningPolicyResult.Allowed -> Unit
            }

            if (autoConfirm && !InstallGuard.isAutoConfirmAllowed(archivePkg)) {
                return 403 to InstallResponse(
                    ok = false,
                    packageName = archivePkg,
                    archiveVersionName = archiveVerName,
                    archiveVersionCode = archiveVerCode,
                    sha256 = sha256,
                    sizeBytes = sizeBytes,
                    autoConfirmRequested = true,
                    errorCode = "AUTO_CONFIRM_NOT_ALLOWED",
                    error = "autoConfirm is strictly restricted to packages starting with '${InstallGuard.AUTO_CONFIRM_PACKAGE_PREFIX}'",
                    durationMs = System.currentTimeMillis() - start,
                )
            }

            val installer = pm.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(archivePkg)
                setSize(apkFile.length())
            }
            val sessionId = installer.createSession(params)
            val actionName = "${service.packageName}.INSTALL_SESSION_${UUID.randomUUID()}"
            val resultDeferred = CompletableDeferred<SessionOutcome>()
            val confirmClicks = AtomicInteger(0)
            var sessionSucceeded = false
            var receiverRegistered = false
            var autoConfirmJob: Job? = null

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    val resultSession = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
                    if (!InstallGuard.matchesInstallCallback(actionName, sessionId, intent.action, resultSession)) return
                    val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    when (status) {
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            val confirmIntent = getParcelableIntentCompat(intent, Intent.EXTRA_INTENT)
                            if (confirmIntent != null) {
                                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                runCatching { service.startActivity(confirmIntent) }
                                    .onFailure { t ->
                                        Log.e(TAG, "Failed to launch installer confirmation UI", t)
                                        resultDeferred.complete(
                                            SessionOutcome(
                                                PackageInstaller.STATUS_FAILURE,
                                                "Failed to launch confirmation UI: ${t.message}",
                                            ),
                                        )
                                    }
                            } else {
                                resultDeferred.complete(
                                    SessionOutcome(
                                        PackageInstaller.STATUS_FAILURE,
                                        "Pending user action without confirmation intent",
                                    ),
                                )
                            }
                        }
                        else -> {
                            resultDeferred.complete(SessionOutcome(status, msg))
                        }
                    }
                }
            }

            try {
                val filter = IntentFilter(actionName)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    service.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    val permission = "${service.packageName}.permission.INSTALL_CALLBACK"
                    service.registerReceiver(receiver, filter, permission, null)
                }
                receiverRegistered = true

                installer.openSession(sessionId).use { session ->
                    session.openWrite("base.apk", 0L, apkFile.length()).use { out ->
                        FileInputStream(apkFile).use { fis ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = fis.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                        session.fsync(out)
                    }
                    // Temporary APK is now safely copied into PackageInstaller session
                    runCatching { apkFile.delete() }

                    val callbackIntent = Intent(actionName).setPackage(service.packageName)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                    val pendingIntent = PendingIntent.getBroadcast(service, sessionId, callbackIntent, flags)
                    session.commit(pendingIntent.intentSender)
                }

                if (autoConfirm && InstallGuard.isAutoConfirmAllowed(archivePkg)) {
                    autoConfirmJob = CoroutineScope(Dispatchers.Default).launch {
                        runAutoConfirmLoop(
                            targetPkg = archivePkg,
                            targetAppLabel = archiveAppLabel,
                            resultDeferred = resultDeferred,
                            clicksCounter = confirmClicks,
                        )
                    }
                }

                val waitMs = timeoutSec.coerceIn(10, 180) * 1000L
                val outcome = withTimeoutOrNull(waitMs) { resultDeferred.await() }
                    ?: return 408 to InstallResponse(
                        ok = false,
                        packageName = archivePkg,
                        archiveVersionName = archiveVerName,
                        archiveVersionCode = archiveVerCode,
                        sha256 = sha256,
                        sizeBytes = sizeBytes,
                        autoConfirmRequested = autoConfirm,
                        autoConfirmClicked = confirmClicks.get(),
                        status = "TIMEOUT",
                        errorCode = "INSTALL_TIMEOUT",
                        error = "Timed out after ${waitMs}ms waiting for PackageInstaller result",
                        durationMs = System.currentTimeMillis() - start,
                    )

                if (outcome.status != PackageInstaller.STATUS_SUCCESS) {
                    return 500 to InstallResponse(
                        ok = false,
                        packageName = archivePkg,
                        archiveVersionName = archiveVerName,
                        archiveVersionCode = archiveVerCode,
                        sha256 = sha256,
                        sizeBytes = sizeBytes,
                        autoConfirmRequested = autoConfirm,
                        autoConfirmClicked = confirmClicks.get(),
                        status = statusName(outcome.status),
                        errorCode = "INSTALL_FAILED",
                        error = outcome.message ?: "PackageInstaller returned ${statusName(outcome.status)}",
                        durationMs = System.currentTimeMillis() - start,
                    )
                }

                sessionSucceeded = true
                // Verify installed version after PackageInstaller reports success
                val installedInfo = getPackageInfoCompat(pm, archivePkg)
                return 200 to InstallResponse(
                    ok = true,
                    packageName = archivePkg,
                    versionName = installedInfo?.versionName ?: archiveVerName,
                    versionCode = installedInfo?.longVersionCode ?: archiveVerCode,
                    archiveVersionName = archiveVerName,
                    archiveVersionCode = archiveVerCode,
                    sha256 = sha256,
                    sizeBytes = sizeBytes,
                    autoConfirmRequested = autoConfirm,
                    autoConfirmClicked = confirmClicks.get(),
                    status = "SUCCESS",
                    durationMs = System.currentTimeMillis() - start,
                )
            } finally {
                autoConfirmJob?.cancel()
                if (receiverRegistered) {
                    runCatching { service.unregisterReceiver(receiver) }
                }
                if (!sessionSucceeded) {
                    runCatching { installer.abandonSession(sessionId) }
                        .onFailure { t -> Log.d(TAG, "abandonSession($sessionId) completed with: ${t.message}") }
                }
            }
        } finally {
            installInProgress.set(false)
            if (apkFile.exists()) {
                runCatching { apkFile.delete() }
            }
        }
    }

    /**
     * Directly traverses installer window roots via AccessibilityNodeInfo and invokes
     * AccessibilityNodeInfo.performAction(ACTION_CLICK) without ever calling or mutating
     * UiTreeExtractor's global @ref map.
     */
    private suspend fun runAutoConfirmLoop(
        targetPkg: String,
        targetAppLabel: String?,
        resultDeferred: CompletableDeferred<SessionOutcome>,
        clicksCounter: AtomicInteger,
    ) {
        val deadline = System.currentTimeMillis() + InstallGuard.AUTO_CONFIRM_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline && !resultDeferred.isCompleted) {
            if (service.emergencyStopManager.isStopped) {
                return
            }
            val clicked = try {
                tryAutoConfirmOnce(targetPkg, targetAppLabel)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                false
            }
            if (clicked) {
                clicksCounter.incrementAndGet()
                delay(800L)
            } else {
                delay(350L)
            }
        }
    }

    private fun tryAutoConfirmOnce(targetPkg: String, targetAppLabel: String?): Boolean {
        val candidateRoots = ArrayList<AccessibilityNodeInfo>()
        val windows = runCatching { service.windows }.getOrNull().orEmpty()
        for (w in windows) {
            val root = runCatching { w.root }.getOrNull() ?: continue
            val rootPkg = root.packageName?.toString()
            if (InstallGuard.isKnownInstallerPackage(rootPkg)) {
                candidateRoots.add(root)
            }
        }
        if (candidateRoots.isEmpty()) {
            val activeRoot = runCatching { service.rootInActiveWindow }.getOrNull()
            if (activeRoot != null && InstallGuard.isKnownInstallerPackage(activeRoot.packageName?.toString())) {
                candidateRoots.add(activeRoot)
            }
        }

        for (root in candidateRoots) {
            val windowPkg = root.packageName?.toString()
            val windowTexts = ArrayList<String>(32)
            val nodePairs = ArrayList<Pair<AccessibilityNodeInfo, InstallerButtonCandidate>>(64)
            var visited = 0

            fun traverse(node: AccessibilityNodeInfo, depth: Int, parentIndex: Int?) {
                if (depth > MAX_WALK_DEPTH || visited >= MAX_WALK_NODES) return
                visited++
                if (!node.isVisibleToUser && depth > 0) return

                val txt = node.text?.toString()?.trim()
                val desc = node.contentDescription?.toString()?.trim()
                if (!txt.isNullOrEmpty()) windowTexts.add(txt)
                if (!desc.isNullOrEmpty()) windowTexts.add(desc)

                val fullClass = node.className?.toString()
                val shortClass = fullClass?.substringAfterLast('.')
                val myIndex = nodePairs.size
                val candidate = InstallerButtonCandidate(
                    index = myIndex,
                    packageName = node.packageName?.toString(),
                    shortClass = shortClass,
                    viewId = node.viewIdResourceName,
                    text = txt,
                    contentDescription = desc,
                    clickable = node.isClickable,
                    enabled = node.isEnabled,
                    visible = node.isVisibleToUser,
                    parentIndex = parentIndex,
                )
                nodePairs.add(node to candidate)

                val childCount = node.childCount
                for (i in 0 until childCount) {
                    val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    traverse(child, depth + 1, myIndex)
                    if (visited >= MAX_WALK_NODES) break
                }
            }

            traverse(root, 0, null)

            val matched = InstallGuard.findConfirmCandidate(
                windowPackageName = windowPkg,
                windowTexts = windowTexts,
                candidates = nodePairs.map { it.second },
                targetPackageName = targetPkg,
                targetAppLabel = targetAppLabel,
            ) ?: continue

            val matchedNode = nodePairs.getOrNull(matched.index)?.first ?: continue
            // Click exactly the adjudicated node; never climb to ancestors findConfirmCandidate did not vet
            if (matchedNode.isEnabled && matchedNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                Log.i(
                    TAG,
                    "Auto-confirmed installer button directly: target=$targetPkg label=${targetAppLabel ?: "-"} " +
                        "btnClass=${matched.shortClass} installerPkg=${matched.packageName}",
                )
                return true
            }
        }
        return false
    }

    companion object {
        private const val TAG = "PicoCU-Installer"
        private const val MAX_WALK_DEPTH = 20
        private const val MAX_WALK_NODES = 400

        fun getPackageInfoCompat(
            pm: PackageManager,
            pkgName: String,
            includeSignatures: Boolean = false,
        ): PackageInfo? {
            val flags = if (includeSignatures) PackageManager.GET_SIGNING_CERTIFICATES else 0
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkgName, PackageManager.PackageInfoFlags.of(flags.toLong()))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkgName, flags)
                }
            }.getOrNull()
        }

        private fun getPackageArchiveInfoCompat(
            pm: PackageManager,
            path: String,
            includeSignatures: Boolean = false,
        ): PackageInfo? {
            val flags = if (includeSignatures) PackageManager.GET_SIGNING_CERTIFICATES else 0
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(flags.toLong()))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageArchiveInfo(path, flags)
                }
            }.getOrNull()
        }

        private fun resolveArchiveLabel(pm: PackageManager, archiveInfo: PackageInfo, apkPath: String): String? {
            return runCatching {
                val appInfo = archiveInfo.applicationInfo ?: return@runCatching null
                appInfo.sourceDir = apkPath
                appInfo.publicSourceDir = apkPath
                appInfo.loadLabel(pm).toString().trim().takeIf { it.isNotEmpty() }
            }.getOrNull()
        }

        private fun extractSigningCertSha256s(info: PackageInfo?): Set<String> {
            val signingInfo = info?.signingInfo ?: return emptySet()
            val sigs = if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            } ?: return emptySet()
            val digest = MessageDigest.getInstance("SHA-256")
            return sigs.map { sig ->
                LocalHttpServer.bytesToHex(digest.digest(sig.toByteArray()))
            }.toSet()
        }

        private fun getParcelableIntentCompat(intent: Intent, key: String): Intent? {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(key, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(key)
            }
        }

        private fun statusName(status: Int): String = when (status) {
            PackageInstaller.STATUS_SUCCESS -> "SUCCESS"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "FAILURE_ABORTED"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "FAILURE_BLOCKED"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "FAILURE_CONFLICT"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "FAILURE_INCOMPATIBLE"
            PackageInstaller.STATUS_FAILURE_INVALID -> "FAILURE_INVALID"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "FAILURE_STORAGE"
            else -> "FAILURE($status)"
        }
    }
}
