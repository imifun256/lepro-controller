package dev.imifun.leprocontroller

import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    @Test fun hsvEncoding() {
        assertEquals("00B403E803E8", Protocol.hsvToLepro(180.0, 1000.0, 1000.0))
        assertEquals(Triple(180, 1000, 1000), Protocol.parseLeproHsv("00B403E803E8"))
        assertNull(Protocol.parseLeproHsv("xyz"))
    }
    @Test fun payloads() {
        assertEquals(mapOf("d1" to 1), Protocol.onPayload(true))
        assertEquals(1000, Protocol.whitePayload(1000, 6500.0)["d4"])
        assertEquals(0, Protocol.whitePayload(500, 2700.0)["d4"])
    }
    @Test fun topicsAndScales() {
        assertEquals("le/123/prp/set", Protocol.topicSet("123"))
        assertTrue(Protocol.subscriptionTopics("123").contains("le/123/prp/rpt"))
        assertEquals(1000, Protocol.pctToBrightness(100.0))
        assertEquals(10, Protocol.pctToBrightness(0.0))
        assertEquals(4000, Protocol.tempToKelvin(Protocol.kelvinToTemp(4000.0)))
    }
    @Test fun macStable() {
        assertEquals(Protocol.persistentMac("A@example.com"),
            Protocol.persistentMac("a@example.com"))
        assertEquals(16, Protocol.persistentMac("a@example.com").length)
    }
}
