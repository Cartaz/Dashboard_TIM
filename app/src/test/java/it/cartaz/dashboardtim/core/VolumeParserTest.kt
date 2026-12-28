package it.cartaz.dashboardtim.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VolumeParserTest {

    @Test
    fun parseUnits() {
        assertEquals(260L, VolumeParser.parseVolumeToBytes("260 B"))
        assertEquals(1024L, VolumeParser.parseVolumeToBytes("1 KB"))
        assertEquals(192L * 1024L * 1024L, VolumeParser.parseVolumeToBytes("192.00 MB"))
        assertEquals(
            Math.rint(192.01 * 1024.0 * 1024.0).toLong(),
            VolumeParser.parseVolumeToBytes("192,01 MB"),
        )
        assertEquals(
            Math.rint(1.5 * 1024.0 * 1024.0 * 1024.0).toLong(),
            VolumeParser.parseVolumeToBytes("1.50 GB"),
        )
        assertNull(VolumeParser.parseVolumeToBytes(""))
        assertNull(VolumeParser.parseVolumeToBytes("invalid"))
        assertNull(VolumeParser.parseVolumeToBytes("1.234,56 MB"))
        assertEquals(0L, VolumeParser.parseVolumeToBytes("0 B"))
        assertNull(VolumeParser.parseVolumeToBytes("-5 MB"))
        assertNull(VolumeParser.parseVolumeToBytes("1. TB"))
        assertEquals(
            (2.5 * 1024.0 * 1024.0).toLong(),
            VolumeParser.parseVolumeToBytes("2.50 MiB"),
        )
        assertNull(VolumeParser.parseVolumeToBytes("99999999999 TB"))
        assertNull(VolumeParser.parseVolumeToBytes("1e30 GB"))
    }

    @Test
    fun formatHelpersParity() {
        assertEquals("0,00 GB", VolumeParser.formatBytesHuman(0L))
        assertEquals("512 B", VolumeParser.formatBytesHuman(512L))
        assertEquals("2 KB", VolumeParser.formatBytesHuman(2048L))
        assertEquals("192,0 MB", VolumeParser.formatBytesHuman(192L * 1024L * 1024L))
        assertEquals(
            "12,34 GB",
            VolumeParser.formatBytesHuman(Math.round(12.34 * TimDefaults.BYTES_PER_GB)),
        )
        assertEquals("237,74 GB", VolumeParser.formatGb(237.74, 2))
        assertEquals("600 GB", VolumeParser.formatGb(600.0, 0))
        assertEquals("18,5%", VolumeParser.formatPercentIt(18.5))
        assertEquals("333 000 0000", VolumeParser.formatMsisdn("3330000000"))
        assertEquals("+393330000000", VolumeParser.formatMsisdn("+393330000000"))
        assertEquals("9.031", VolumeParser.formatIntIt(9031L))
        assertEquals("695", VolumeParser.formatIntIt(695L))
        assertEquals("1.234.567", VolumeParser.formatIntIt(1_234_567L))
    }
}
