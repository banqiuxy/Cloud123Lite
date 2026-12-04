package com.banqiu.thirdparty123pan

import com.banqiu.thirdparty123pan.di.webTransferSignature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.util.TimeZone

class WebTransferSignatureTest {
    @Test fun matchesFixedWebProtocolVectors() {
        assertEquals("493461116" to "1794112175-1234567-3442419488",
            webTransferSignature("/b/api/v2/file/download_info", 1794112175, 1234567))
        assertEquals("493461116" to "1794112175-7654321-1984957984",
            webTransferSignature("/b/api/file/upload_complete/v2", 1794112175, 7654321))
    }

    @Test fun deviceTimezoneDoesNotChangeTheRequestSignature() {
        val old = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            assertEquals("493461116" to "1794112175-1234567-3442419488",
                webTransferSignature("/b/api/v2/file/download_info", 1794112175, 1234567))
        } finally {
            TimeZone.setDefault(old)
        }
    }

    @Test fun changingThePathChangesTheSignature() {
        assertNotEquals(webTransferSignature("/b/api/file/info", 1794112175, 1234567).second,
            webTransferSignature("/b/api/file/upload_request", 1794112175, 1234567).second)
    }
}
