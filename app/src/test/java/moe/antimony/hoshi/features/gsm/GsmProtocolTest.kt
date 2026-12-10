package moe.antimony.hoshi.features.gsm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GsmProtocolTest {
    @Test
    fun bookUuidMatchesDesktopAndNormalizesNfc() {
        assertEquals(
            "5844d3b4-0be5-5bd8-81bf-cbad0420e955",
            GsmProtocol.bookUuid("がっこう"),
        )
        assertEquals(
            "5844d3b4-0be5-5bd8-81bf-cbad0420e955",
            GsmProtocol.bookUuid("か\u3099っこう"),
        )
        assertEquals(
            "062474e1-e2aa-54ba-be0f-a4d35eedd0eb",
            GsmProtocol.bookUuid("folder-a"),
        )
    }

    @Test
    fun givenIdentifierUsesCycleOneWithoutSuffixAndRereadSuffixOtherwise() {
        assertEquals("2:10-42", GsmProtocol.givenIdentifier(spine = 2, startChar = 10, endChar = 42, cycle = 1))
        assertEquals("2:10-42:r2", GsmProtocol.givenIdentifier(spine = 2, startChar = 10, endChar = 42, cycle = 2))
        assertEquals("2:10-42:r3", GsmProtocol.givenIdentifier(spine = 2, startChar = 10, endChar = 42, cycle = 3))
    }

    @Test
    fun cleanTextCollapsesWhitespaceAndDefaultsBlankTitle() {
        assertEquals("hello world", GsmProtocol.cleanLineText("  hello\r\n\tworld\u00A0"))
        assertEquals("Untitled", GsmProtocol.cleanBookTitle(" \n\t\uFEFF "))
    }

    @Test
    fun computeBatchTimestampsRespectsRapidFlipClampingAndMonotonicSpacing() {
        val longLine = GsmCapturedBlock(0, 25, "あいうえおかきくけこさしすせそたちつてとなにぬねの")
        assertEquals(
            emptyList<Double>(),
            GsmProtocol.computeBatchTimestamps(listOf(longLine), activeDwellSecs = 0.20, leaveTs = 1000.0, prevMaxTs = null),
        )
        assertEquals(
            emptyList<Double>(),
            GsmProtocol.computeBatchTimestamps(listOf(longLine), activeDwellSecs = 0.40, leaveTs = 1000.0, prevMaxTs = null),
        )

        val shortBlocks = listOf(
            GsmCapturedBlock(0, 4, "1234"),
            GsmCapturedBlock(4, 10, "123456"),
        )
        // Total chars = 10 -> charCap = 10 / 0.5 = 20.0s even if dwell was 500s
        val clamped = GsmProtocol.computeBatchTimestamps(shortBlocks, activeDwellSecs = 500.0, leaveTs = 1000.0, prevMaxTs = null)
        assertEquals(2, clamped.size)
        assertEquals(988.0, clamped[0], 1e-6) // 980 + 20 * 0.4
        assertEquals(1000.0, clamped[1], 1e-6)

        // Monotonic spacing after prevMaxTs >= leaveTs
        val bumped = GsmProtocol.computeBatchTimestamps(shortBlocks, activeDwellSecs = 2.0, leaveTs = 1000.0, prevMaxTs = 1000.5)
        assertEquals(2, bumped.size)
        assertTrue(bumped[0] >= 1000.501 - 1e-9)
        assertTrue(bumped[1] >= bumped[0] + 0.001 - 1e-9)
    }

    @Test
    fun overlapRatioMeasuresMergedCoverageFraction() {
        val ratio = GsmProtocol.overlapRatio(
            startChar = 10,
            endChar = 20,
            existing = listOf(8..14, 13..18),
        )
        assertEquals(0.8, ratio, 1e-6)
    }

    @Test
    fun formatExstaticCsvEscapesSpecialCharactersAndFormatsThreeDecimals() {
        val csv = GsmProtocol.formatExstaticCsv(
            listOf(
                GsmCsvRow(
                    uuid = "uuid-1",
                    givenIdentifier = "0:1-5",
                    name = "Book, \"Vol 1\"",
                    line = "Line 1\nLine 2",
                    time = 1700000000.5,
                ),
            ),
        )
        assertEquals(
            "uuid,given_identifier,name,line,time\n" +
                "uuid-1,0:1-5,\"Book, \"\"Vol 1\"\"\",\"Line 1\nLine 2\",1700000000.500\n",
            csv,
        )
    }

    @Test
    fun gsmUrlValidatorAcceptsLanTailscaleAndPublicHttpsAndRejectsUnsafeUrls() {
        val validUrls = listOf(
            "http://localhost:7275/",
            "http://127.0.0.1:7275",
            "http://192.168.1.42:7275",
            "http://10.0.0.5:7275",
            "http://172.16.0.9:7275",
            "http://100.64.0.1:7275",
            "http://100.127.255.254:7275",
            "http://desktop-box.ts.net:7275",
            "https://gsm.example.com",
        )
        for (url in validUrls) {
            assertTrue("$url should be valid", GsmUrlValidator.validate(url) is GsmUrlValidationResult.Valid)
        }
        assertEquals(
            "http://192.168.1.42:7275",
            (GsmUrlValidator.validate("  http://192.168.1.42:7275/  ") as GsmUrlValidationResult.Valid).baseUrl,
        )

        assertTrue((GsmUrlValidator.validate("  ") as GsmUrlValidationResult.Invalid).error is GsmUrlException.Empty)
        assertTrue((GsmUrlValidator.validate("not-a-url") as GsmUrlValidationResult.Invalid).error is GsmUrlException.Invalid)
        assertTrue((GsmUrlValidator.validate("http://example.com:7275") as GsmUrlValidationResult.Invalid).error is GsmUrlException.PublicHttp)
        assertTrue((GsmUrlValidator.validate("http://100.63.255.254:7275") as GsmUrlValidationResult.Invalid).error is GsmUrlException.PublicHttp)
        assertTrue((GsmUrlValidator.validate("http://100.128.0.1:7275") as GsmUrlValidationResult.Invalid).error is GsmUrlException.PublicHttp)
        assertTrue((GsmUrlValidator.validate("http://user:pass@localhost:7275") as GsmUrlValidationResult.Invalid).error is GsmUrlException.UnsupportedCredentialsOrQuery)
        assertTrue((GsmUrlValidator.validate("http://localhost:7275?foo=bar") as GsmUrlValidationResult.Invalid).error is GsmUrlException.UnsupportedCredentialsOrQuery)
        assertTrue((GsmUrlValidator.validate("http://localhost:7275#hash") as GsmUrlValidationResult.Invalid).error is GsmUrlException.UnsupportedCredentialsOrQuery)
    }
}
