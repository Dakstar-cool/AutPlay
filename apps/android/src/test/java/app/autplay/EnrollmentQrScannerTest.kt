package app.autplay

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import app.autplay.application.profilepairing.OriginNormalizer
import app.autplay.application.selfpairing.SelfPairingIdentity
import app.autplay.application.selfpairing.SelfPairingQr
import app.autplay.ui.signInServerOriginFromQr
import java.time.Instant

class EnrollmentQrScannerTest {
    @Test
    fun wrongPurposeOnlyReturnsGuidanceAndNeverAnOriginFromInsideThePhoneCode() {
        val server = "https://mobile.test:8443"
        val id = "11111111-1111-4111-8111-111111111111"
        val phone = SelfPairingQr(
            id, SelfPairingIdentity(id, 1, "b".repeat(64), server, server),
            Instant.parse("2024-01-01T00:00:00Z"), "A".repeat(43).toByteArray(),
        ).use { it.encode().toString(Charsets.UTF_8) }
        assertEquals(R.string.account_start_use_phone_qr, qrPurposeMismatch(QrScanPurpose.Server, phone))
        assertEquals(R.string.account_start_use_server_qr, qrPurposeMismatch(QrScanPurpose.Phone, server))
        assertNull(signInServerOriginFromQr(phone))
        assertNull(qrPurposeMismatch(QrScanPurpose.Phone, phone))
        assertNull(qrPurposeMismatch(QrScanPurpose.Server, server))
        for (purpose in listOf(QrScanPurpose.AccountInvitation, QrScanPurpose.DeviceInvitation, QrScanPurpose.Generic)) {
            assertNull(qrPurposeMismatch(purpose, phone))
            assertNull(qrPurposeMismatch(purpose, server))
        }
    }

    @Test
    fun ambiguousInputsAreNotClassifiedAsServerOrPhone() {
        for (value in listOf(
            """{"format":"autplay-self-device-pairing"}""", """{"invitation_secret":"fixture"}""",
            "https://user:password@server.test", "https://server.test/?secret=fixture", "x".repeat(4097),
        )) {
            assertNull(qrPurposeMismatch(QrScanPurpose.Server, value))
            assertNull(qrPurposeMismatch(QrScanPurpose.Phone, value))
            assertNull(signInServerOriginFromQr(value))
        }
    }

    @Test
    fun decodesServerAddressGeneratedByAdminWebWithItsPortPreserved() {
        val rows = requireNotNull(javaClass.getResourceAsStream("/server-connection-qr.txt"))
            .bufferedReader().use { it.readLines() }.filterNot { it.startsWith("#") }
        val scale = 8
        val width = rows.size * scale
        val luma = ByteArray(width * width) { index ->
            if (rows[(index / width) / scale][(index % width) / scale] == '1') 0 else 0xff.toByte()
        }
        val origin = decodeQrLuminance(luma, width, width)

        assertEquals("https://mobile.test:8443", origin)
        assertEquals(origin, OriginNormalizer.normalize(origin))
    }

    @Test
    fun decodesDeviceInvitationWithoutTakingPicture() {
        val invitation = "{\"invitation_id\":\"11111111-1111-4111-8111-111111111111\",\"invitation_secret\":\"test-only\"}"
        val matrix = QRCodeWriter().encode(invitation, BarcodeFormat.QR_CODE, 384, 384)
        val luma = ByteArray(matrix.width * matrix.height) { index ->
            if (matrix[index % matrix.width, index / matrix.width]) 0 else 0xff.toByte()
        }

        assertEquals(invitation, decodeQrLuminance(luma, matrix.width, matrix.height))
    }
}
