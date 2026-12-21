package nook.core.update.internal

import nook.core.common.error.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ApkVerificationTest {
    private val official = "a1".repeat(32)
    private val rotated = "b2".repeat(32)
    private val foreign = "c3".repeat(32)
    private val installed = ApkIdentity("app.nook.together", 100, setOf(official), setOf(official))

    private fun apk(
        pkg: String = "app.nook.together",
        code: Long = 103,
        signers: Set<String> = setOf(official),
        current: Set<String> = signers,
    ) = ApkIdentity(pkg, code, signers, current)

    private fun check(apk: ApkIdentity?, inst: ApkIdentity? = installed) =
        ApkVerification.check(apk, inst, "app.nook.together", 103)?.code

    @Test
    fun `the official next version passes`() = assertNull(check(apk()))

    @Test
    fun `a key rotated with APK Signature Scheme v3 passes`() =
        assertNull(check(apk(signers = setOf(official, rotated), current = setOf(rotated))))

    @Test
    fun `wrong package, version, or unreadable files fail verification`() {
        listOf(
            check(null),
            check(apk(pkg = "app.nook.evil")),
            check(apk(code = 102)),
            check(apk(), inst = null),
            check(apk(), inst = installed.copy(currentSigners = emptySet())),
            check(apk(signers = emptySet())),
        ).forEach { assertEquals(ErrorCode.PLATFORM_UPDATE_VERIFICATION_FAILED, it) }
    }

    @Test
    fun `another signing key is a signer mismatch, which is not retryable`() {
        assertEquals(ErrorCode.PLATFORM_UPDATE_SIGNER_MISMATCH, check(apk(signers = setOf(foreign))))
        assertEquals(false, ErrorCode.PLATFORM_UPDATE_SIGNER_MISMATCH.retryable)
    }
}
