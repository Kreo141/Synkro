package com.synkro.server.ui.pairing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Task S-06 canonical cross-app QR pairing URI format matching Desktop Client C-05:
 * synkro://pair?v=1&host=<host>&port=8443&code=<8-char>&spki=<url-encoded>&name=<url-encoded>
 */
class QrPairingUriTest {

    @Test
    fun buildAndParse_roundTripsCanonicalCrossAppQrUri() {
        val spki = "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU"
        val original = QrPairingPayload(
            version = 1,
            host = "pixel9.tailnet.ts.net",
            port = 8443,
            code = "K7M9P2XQ",
            spki = spki,
            name = "Pixel 9 Pro",
        )

        val uri = QrPairingUri.build(original)
        assertEquals(
            "synkro://pair?v=1&host=pixel9.tailnet.ts.net&port=8443&code=K7M9P2XQ&spki=sha256%3A47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU&name=Pixel%209%20Pro",
            uri,
        )

        val parsed = QrPairingUri.parse(uri)
        assertEquals(original, parsed)
    }

    @Test
    fun parse_rejectsInvalidSchemeOrMissingFields() {
        assertNull(QrPairingUri.parse("https://example.com/pair"))
        assertNull(QrPairingUri.parse("synkro://pair?"))
        assertNull(QrPairingUri.parse("synkro://pair?v=1&host=100.64.0.1&port=8443"))
        assertNull(QrPairingUri.parse("synkro://pair?v=1&host=100.64.0.1&port=99999&code=K7M9P2XQ&spki=sha256%3Aabc&name=Phone"))
    }

    @Test
    fun build_encodesIpAddressAndSpecialDeviceNameSafely() {
        val payload = QrPairingPayload(
            host = "100.64.12.34",
            port = 8443,
            code = "ABCD2345",
            spki = "sha256:abc_123-XYZ",
            name = "Ako's Phone & Test",
        )
        val uri = QrPairingUri.build(payload)
        assertTrue(uri.startsWith("synkro://pair?v=1&host=100.64.12.34&port=8443&"))
        assertEquals(payload, QrPairingUri.parse(uri))
    }
}
