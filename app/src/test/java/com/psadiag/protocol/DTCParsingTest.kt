package com.psadiag.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DTCParsingTest {

    private fun hex(s: String) = s.trim().split(" ").map { it.toInt(16) }

    @Test
    fun decodeDTC_allFourLetters() {
        assertEquals("P0420", DTCManager.decodeDTC(0x04, 0x20))
        assertEquals("P2463", DTCManager.decodeDTC(0x24, 0x63))
        assertEquals("C1234", DTCManager.decodeDTC(0x52, 0x34))
        assertEquals("B1A2B", DTCManager.decodeDTC(0x9A, 0x2B))
        assertEquals("U0100", DTCManager.decodeDTC(0xC1, 0x00))
    }

    @Test
    fun records_areFourBytesEach() {
        // 59 02 mask | P0420-00 status 09 | P2463-11 status 08
        val dtcs = DTCManager.parseDTCRecords(hex("59 02 FF 04 20 00 09 24 63 11 08"))
        assertEquals(listOf("P0420", "P2463"), dtcs.map { it.code })
        assertTrue(dtcs[0].isActive)
        assertTrue(dtcs[0].isStored)
        assertFalse(dtcs[1].isActive)
        assertEquals(0x11, dtcs[1].failureType)
    }

    @Test
    fun dtcsThatAreOnlyNotTested_areNotFaults() {
        // status 0x50 = not completed since clear / this cycle: supported, but not failing
        val dtcs = DTCManager.parseDTCRecords(hex("59 02 FF 04 20 00 50 24 63 00 08"))
        assertEquals(listOf("P2463"), dtcs.map { it.code })
    }

    @Test
    fun noRecords_meansNoFaults() {
        assertTrue(DTCManager.parseDTCRecords(hex("59 02 FF")).isEmpty())
    }

    @Test
    fun truncatedTrailingRecord_isDropped() {
        assertEquals(1, DTCManager.parseDTCRecords(hex("59 02 FF 04 20 00 09 24 63")).size)
    }

    @Test
    fun injectorCorrections_areSignedPerCylinder() {
        val c = PSARealDIDs.decodeInjectorCorrections(hex("00 64 FF 9C 00 32 FF CE"))
        assertEquals(listOf(1.0, -1.0, 0.5, -0.5), c)
    }
}
