package dev.lethewind.picocu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallGuardTest {

    private fun btn(
        index: Int,
        pkg: String,
        text: String?,
        shortClass: String = "Button",
        clickable: Boolean = true,
        enabled: Boolean = true,
        visible: Boolean = true,
    ) = InstallerButtonCandidate(
        index = index,
        packageName = pkg,
        shortClass = shortClass,
        viewId = "android:id/button1",
        text = text,
        contentDescription = null,
        clickable = clickable,
        enabled = enabled,
        visible = visible,
    )

    @Test
    fun installationCallbackMustMatchBothCurrentActionAndSession() {
        assertTrue(InstallGuard.matchesInstallCallback("current", 7, "current", 7))
        assertFalse(InstallGuard.matchesInstallCallback("current", 7, "previous", 7))
        assertFalse(InstallGuard.matchesInstallCallback("current", 7, null, 7))
        assertFalse(InstallGuard.matchesInstallCallback("current", 7, "current", 8))
        assertFalse(InstallGuard.matchesInstallCallback("current", 7, "current", -1))
    }

    @Test
    fun enforcesStrictDevLethewindPrefixWhitelistForAutoConfirm() {
        assertTrue(InstallGuard.isAutoConfirmAllowed("dev.lethewind.bilispace"))
        assertTrue(InstallGuard.isAutoConfirmAllowed("dev.lethewind.picocu"))
        assertTrue(InstallGuard.isAutoConfirmAllowed("dev.lethewind.app.debug"))

        assertFalse(InstallGuard.isAutoConfirmAllowed(null))
        assertFalse(InstallGuard.isAutoConfirmAllowed(""))
        assertFalse(InstallGuard.isAutoConfirmAllowed("dev.lethewind"))
        assertFalse(InstallGuard.isAutoConfirmAllowed("dev.lethewind."))
        assertFalse(InstallGuard.isAutoConfirmAllowed("dev.lethewind2.bilispace"))
        assertFalse(InstallGuard.isAutoConfirmAllowed("com.dev.lethewind.bilispace"))
        assertFalse(InstallGuard.isAutoConfirmAllowed("com.android.settings"))
        assertFalse(InstallGuard.isAutoConfirmAllowed("com.evil.malware"))
        assertFalse(InstallGuard.isAutoConfirmAllowed("dev.lethewind..invalid"))
        assertFalse(InstallGuard.isAutoConfirmAllowed("dev.lethewind.bad pkg"))
    }

    @Test
    fun rejectsPermissionControllerAndFuzzyInstallerPackageNames() {
        assertTrue(InstallGuard.isKnownInstallerPackage("com.android.packageinstaller"))
        assertTrue(InstallGuard.isKnownInstallerPackage("com.google.android.packageinstaller"))
        assertTrue(InstallGuard.isKnownInstallerPackage("com.pico.packageinstaller"))
        assertTrue(InstallGuard.isKnownInstallerPackage("com.picoxr.packageinstaller"))
        assertTrue(InstallGuard.isKnownInstallerPackage("com.bytedance.pico.packageinstaller"))

        // P1-1: Permission controllers and arbitrary *installer* packages MUST be rejected
        assertFalse(InstallGuard.isKnownInstallerPackage("com.android.permissioncontroller"))
        assertFalse(InstallGuard.isKnownInstallerPackage("com.google.android.permissioncontroller"))
        assertFalse(InstallGuard.isKnownInstallerPackage("com.evil.packageinstaller"))
        assertFalse(InstallGuard.isKnownInstallerPackage("com.evil.fakeinstaller"))
        assertFalse(InstallGuard.isKnownInstallerPackage("dev.lethewind.picocu"))
    }

    @Test
    fun acceptsOnlyExplicitInstallOrUpdateLabelsAndRejectsGenericButtons() {
        assertTrue(InstallGuard.isConfirmButtonLabel("安装"))
        assertTrue(InstallGuard.isConfirmButtonLabel("更新"))
        assertTrue(InstallGuard.isConfirmButtonLabel("继续安装"))
        assertTrue(InstallGuard.isConfirmButtonLabel("仍然安装"))
        assertTrue(InstallGuard.isConfirmButtonLabel("Install"))
        assertTrue(InstallGuard.isConfirmButtonLabel("Update"))
        assertTrue(InstallGuard.isConfirmButtonLabel("Install anyway"))

        // Generic / dangerous buttons MUST NOT match
        assertFalse(InstallGuard.isConfirmButtonLabel("允许"))
        assertFalse(InstallGuard.isConfirmButtonLabel("Allow"))
        assertFalse(InstallGuard.isConfirmButtonLabel("确定"))
        assertFalse(InstallGuard.isConfirmButtonLabel("OK"))
        assertFalse(InstallGuard.isConfirmButtonLabel("继续"))
        assertFalse(InstallGuard.isConfirmButtonLabel("Continue"))
        assertFalse(InstallGuard.isConfirmButtonLabel("取消"))
        assertFalse(InstallGuard.isConfirmButtonLabel("Cancel"))
        assertFalse(InstallGuard.isConfirmButtonLabel("拒绝"))
        assertFalse(InstallGuard.isConfirmButtonLabel("卸载"))
        assertFalse(InstallGuard.isConfirmButtonLabel("Uninstall"))
    }

    @Test
    fun verifiesTargetAppLabelAndExcludesUninstallDialogs() {
        val installerPkg = "com.google.android.packageinstaller"
        val cancelBtn = btn(0, installerPkg, "取消")
        val updateBtn = btn(1, installerPkg, "更新")
        val foreignBtn = btn(2, "com.evil.packageinstaller", "安装")

        // 1. Valid dialog mentioning app label -> matches Update button
        val matched = InstallGuard.findConfirmCandidate(
            windowPackageName = installerPkg,
            windowTexts = listOf("哔哩空间", "要更新此应用吗？", "取消", "更新"),
            candidates = listOf(cancelBtn, updateBtn, foreignBtn),
            targetPackageName = "dev.lethewind.bilispace",
            targetAppLabel = "哔哩空间",
        )
        assertNotNull(matched)
        assertEquals(1, matched!!.index)

        // 2. Dialog mentioning a DIFFERENT app -> MUST NOT click
        val wrongApp = InstallGuard.findConfirmCandidate(
            windowPackageName = installerPkg,
            windowTexts = listOf("恶意软件", "要安装此应用吗？", "安装"),
            candidates = listOf(btn(0, installerPkg, "安装")),
            targetPackageName = "dev.lethewind.bilispace",
            targetAppLabel = "哔哩空间",
        )
        assertNull(wrongApp)

        // 3. Uninstall dialog mentioning target app -> MUST NOT click
        val uninstallZh = InstallGuard.findConfirmCandidate(
            windowPackageName = installerPkg,
            windowTexts = listOf("哔哩空间", "要卸载此应用吗？", "安装"),
            candidates = listOf(btn(0, installerPkg, "安装")),
            targetPackageName = "dev.lethewind.bilispace",
            targetAppLabel = "哔哩空间",
        )
        assertNull(uninstallZh)

        val uninstallEn = InstallGuard.findConfirmCandidate(
            windowPackageName = installerPkg,
            windowTexts = listOf("dev.lethewind.bilispace", "Do you want to uninstall this app?", "Install"),
            candidates = listOf(btn(0, installerPkg, "Install")),
            targetPackageName = "dev.lethewind.bilispace",
            targetAppLabel = "哔哩空间",
        )
        assertNull(uninstallEn)

        // 4. Permission controller window -> MUST NOT click even with matching label
        val permDialog = InstallGuard.findConfirmCandidate(
            windowPackageName = "com.google.android.permissioncontroller",
            windowTexts = listOf("哔哩空间", "允许访问位置信息吗？", "安装"),
            candidates = listOf(btn(0, "com.google.android.permissioncontroller", "安装")),
            targetPackageName = "dev.lethewind.bilispace",
            targetAppLabel = "哔哩空间",
        )
        assertNull(permDialog)

        // 5. Non-whitelisted target package -> MUST NOT click
        val nonWhitelisted = InstallGuard.findConfirmCandidate(
            windowPackageName = installerPkg,
            windowTexts = listOf("com.other.app", "Install"),
            candidates = listOf(btn(0, installerPkg, "Install")),
            targetPackageName = "com.other.app",
            targetAppLabel = "OtherApp",
        )
        assertNull(nonWhitelisted)
    }

    @Test
    fun verifiesSigningCertificateBindingAndFreshInstallWhitelist() {
        val certA = setOf("a".repeat(64))
        val certB = setOf("b".repeat(64))

        // Already installed + same signing cert -> Allowed
        assertEquals(
            SigningPolicyResult.Allowed,
            InstallGuard.verifySigningPolicy("dev.lethewind.bilispace", certA, certA),
        )

        // Already installed + different signing cert -> Rejected SIGNATURE_MISMATCH
        val mismatch = InstallGuard.verifySigningPolicy("dev.lethewind.bilispace", certA, certB)
        assertTrue(mismatch is SigningPolicyResult.Rejected)
        assertEquals("SIGNATURE_MISMATCH", (mismatch as SigningPolicyResult.Rejected).errorCode)

        // Fresh install of dev.lethewind.* -> Allowed
        assertEquals(
            SigningPolicyResult.Allowed,
            InstallGuard.verifySigningPolicy("dev.lethewind.bilispace", null, certA),
        )

        // Fresh install of non-whitelisted package -> Rejected INSTALL_PACKAGE_NOT_ALLOWED
        val foreignFresh = InstallGuard.verifySigningPolicy("com.evil.malware", null, certA)
        assertTrue(foreignFresh is SigningPolicyResult.Rejected)
        assertEquals("INSTALL_PACKAGE_NOT_ALLOWED", (foreignFresh as SigningPolicyResult.Rejected).errorCode)

        // Missing APK signature -> Rejected APK_SIGNATURE_MISSING
        val missingSig = InstallGuard.verifySigningPolicy("dev.lethewind.bilispace", null, emptySet())
        assertTrue(missingSig is SigningPolicyResult.Rejected)
        assertEquals("APK_SIGNATURE_MISSING", (missingSig as SigningPolicyResult.Rejected).errorCode)
    }

    @Test
    fun abandonsStalePackageInstallerSessionsResilientlyOnStartup() {
        val abandoned = ArrayList<Int>()
        val count = InstallGuard.abandonStaleSessionIds(listOf(101, 102, 103)) { id ->
            if (id == 102) throw SecurityException("Already closed")
            abandoned.add(id)
        }
        assertEquals(2, count)
        assertEquals(listOf(101, 103), abandoned)
    }

    private val picoInstaller = "com.pico.packageinstaller"

    private fun view(index: Int, parent: Int?, text: String? = null, clickable: Boolean = false, enabled: Boolean = true, pkg: String = picoInstaller) =
        InstallerButtonCandidate(
            index = index, packageName = pkg, shortClass = if (text != null) "TextView" else "View", viewId = null, text = text,
            contentDescription = null, clickable = clickable, enabled = enabled, visible = true, parentIndex = parent,
        )

    private fun confirm(vararg nodes: InstallerButtonCandidate) = InstallGuard.findConfirmCandidate(
        windowPackageName = picoInstaller,
        windowTexts = listOf("PicoCU") + nodes.mapNotNull { it.text },
        candidates = nodes.toList(),
        targetPackageName = "dev.lethewind.picocu",
        targetAppLabel = "PicoCU",
    )?.index

    @Test
    fun picoOs64ClickableViewWrappingInstallTextIsConfirmed() {
        // Root > row > [View(clickable) > "取消"], [View(clickable) > "安装"]
        val dialog = arrayOf(
            view(0, null), view(1, 0, "要更新此应用吗？"), view(2, 0),
            view(3, 2, clickable = true), view(4, 3, "取消"),
            view(5, 2, clickable = true), view(6, 5, "安装"),
        )
        assertEquals(5, confirm(*dialog))
        // Up to three hops, not four
        assertEquals(0, confirm(view(0, null, clickable = true), view(1, 0), view(2, 1), view(3, 2, "安装")))
        assertNull(confirm(view(0, null, clickable = true), view(1, 0), view(2, 1), view(3, 2), view(4, 3, "安装")))
    }

    @Test
    fun unsafeContainersAreNeverClicked() {
        // Whole dialog is clickable and also wraps a cancel / permission text
        for (other in listOf("取消", "Cancel", "允许来自此来源的应用", "授予权限", "Don't allow")) {
            assertNull(other, confirm(view(0, null, clickable = true), view(1, 0, other), view(2, 0, "安装")))
        }
        // Disabled button: do not climb past it to a larger clickable ancestor
        assertNull(confirm(view(0, null, clickable = true), view(1, 0, clickable = true, enabled = false), view(2, 1, "安装")))
        assertNull(confirm(view(0, null, clickable = true, pkg = "com.evil"), view(1, 0, "安装")))
        assertNull("no clickable ancestor", confirm(view(0, null), view(1, 0, "安装")))
        assertNull("uninstall dialog", confirm(view(0, null), view(1, 0, "要卸载吗"), view(2, 0, clickable = true), view(3, 2, "安装")))
    }
}
