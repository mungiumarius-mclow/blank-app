package com.psadiag.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ElmResponseParserTest {

    private fun hex(s: String) = s.trim().split(" ").map { it.toInt(16) }

    @Test
    fun singleFrame_obd2_rpm_fromRealLog() {
        val msg = ElmResponseParser.firstMessage("7E8 04 41 0C 0C 5E", "7E8")!!
        assertEquals("7E8", msg.source)
        assertEquals(hex("41 0C 0C 5E"), msg.payload)
        assertTrue(msg.complete)
    }

    @Test
    fun singleFrame_paddingIsNotPartOfThePayload() {
        // CAN frames are padded to 8 bytes; only the 4 bytes announced by the PCI count
        val msg = ElmResponseParser.firstMessage("7E8 04 62 D4 60 5A AA AA AA")!!
        assertEquals(hex("62 D4 60 5A"), msg.payload)
    }

    @Test
    fun multiFrame_isReassembledToTheAnnouncedLength() {
        // 62 D4 82 + 8 data bytes = 11 bytes (0x00B)
        val response = """
            7E8 10 0B 62 D4 82 00 64 FF
            7E8 21 9C 00 32 FF CE 00 00
        """.trimIndent()
        val msg = ElmResponseParser.firstMessage(response, "7E8")!!
        assertEquals(hex("62 D4 82 00 64 FF 9C 00 32 FF CE"), msg.payload)
        assertTrue(msg.complete)
    }

    @Test
    fun multiFrame_missingConsecutiveFramesIsFlaggedIncomplete() {
        val msg = ElmResponseParser.firstMessage("7E8 10 0B 62 D4 82 00 64 FF")!!
        assertFalse(msg.complete)
        assertEquals(hex("62 D4 82 00 64 FF"), msg.payload)
    }

    @Test
    fun responsePending_isSkippedAndTheRealAnswerReturned() {
        val response = "7E8 03 7F 22 78\n7E8 04 62 D4 60 5A"
        val msg = ElmResponseParser.firstMessage(response, "7E8")!!
        assertEquals(hex("62 D4 60 5A"), msg.payload)
    }

    @Test
    fun onlyResponsePending_meansNoAnswer() {
        assertNull(ElmResponseParser.firstMessage("7E8 03 7F 22 78", "7E8"))
    }

    @Test
    fun negativeResponse_isRecognised() {
        val msg = ElmResponseParser.firstMessage("7E8 03 7F 22 31", "7E8")!!
        assertTrue(msg.isNegative)
        assertEquals(0x31, msg.payload[2])
    }

    @Test
    fun dataByte7F_isNotANegativeResponse() {
        val msg = ElmResponseParser.firstMessage("7E8 05 62 D4 21 7F 10", "7E8")!!
        assertFalse(msg.isNegative)
    }

    @Test
    fun answersFromOtherEcus_areIgnored() {
        val response = "7E9 06 41 00 98 18 80 01\n7E8 06 41 00 BE 3F A8 13"
        assertEquals("7E8", ElmResponseParser.firstMessage(response, "7E8")!!.source)
        assertEquals(2, ElmResponseParser.parseMessages(response).size)
    }

    @Test
    fun adapterMessages_yieldNoMessage() {
        for (text in listOf("NO DATA", "CAN ERROR", "STOPPED", "?", "OK", "UNABLE TO CONNECT", "BUFFER FULL", "")) {
            assertTrue(text, ElmResponseParser.parseMessages(text).isEmpty())
        }
    }

    @Test
    fun interleavedMultiFrameFromTwoEcus_areKeptApart() {
        val response = """
            7E8 10 08 62 F0 80 41 42 43
            7E9 10 08 62 F0 80 58 59 5A
            7E8 21 44 45 00 00 00 00 00
            7E9 21 57 56 00 00 00 00 00
        """.trimIndent()
        val msgs = ElmResponseParser.parseMessages(response)
        assertEquals(hex("62 F0 80 41 42 43 44 45"), msgs.first { it.source == "7E8" }.payload)
        assertEquals(hex("62 F0 80 58 59 5A 57 56"), msgs.first { it.source == "7E9" }.payload)
    }
}

/**
 * Frames taken from other open-source PSA projects, re-spaced to the ATH1/ATS1 layout
 * this app uses (the originals were logged with ATS0).
 */
class RealCaptureTest {

    private fun hex(s: String) = s.trim().split(" ").map { it.toInt(16) }

    @Test
    fun absEcu_negativeResponse_requestOutOfRange() {
        // coraxx/EvBatteryInspector log: ATSH6AD, 22F190 -> "68D037F2231"
        val msg = ElmResponseParser.firstMessage("68D 03 7F 22 31", "68D")!!
        assertTrue(msg.isNegative)
        assertEquals(0x31, msg.payload[2])
    }

    @Test
    fun multiFrame_19bytes_threeFrames() {
        // Same log, 22D442 -> total length 0x013, payload 62 D4 42 + 16 x 2D
        val response = """
            694 10 13 62 D4 42 2D 2D 2D
            694 21 2D 2D 2D 2D 2D 2D 2D
            694 22 2D 2D 2D 2D 2D 2D AA
        """.trimIndent()
        val msg = ElmResponseParser.firstMessage(response, "694")!!
        assertTrue(msg.complete)
        assertEquals(19, msg.payload.size)
        assertEquals(hex("62 D4 42"), msg.payload.take(3))
        assertTrue(msg.payload.drop(3).all { it == 0x2D })
    }

    @Test
    fun kwpPositiveResponse_readLocalIdentifier() {
        // lanceur-308 (EDC16C34): 21 10 -> 61 10 00 02 25 B1 (odometer 140721 km)
        val msg = ElmResponseParser.firstMessage("688 06 61 10 00 02 25 B1 00", "688")!!
        assertEquals(hex("61 10 00 02 25 B1"), msg.payload)
        assertEquals(140721, msg.payload.drop(2).fold(0) { acc, b -> acc * 256 + b })
    }

    @Test
    fun psaUdsFaultList_190209_layout() {
        // PSA-RE UDS.yml: each DTC is 2 bytes code + failure type byte + status byte
        val dtcs = DTCManager.parseDTCRecords(hex("59 02 09 00 01 13 09"))
        assertEquals("P0001", dtcs.single().code)
        assertEquals(0x13, dtcs.single().failureType)
    }
}
