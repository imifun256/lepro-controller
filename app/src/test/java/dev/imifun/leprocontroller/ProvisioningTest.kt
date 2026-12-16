package dev.imifun.leprocontroller

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Byte-exact vectors captured by executing the official
 * libiot-core.so (init_msg / searchDeviceInfo / requestBond) under
 * Unicorn with MAC AC:15:18:19:70:82, MTU 512, time 1765890000 and
 * rand() = 0x7473001c. No user secrets: MAC/random are test values.
 */
class ProvisioningTest {
    private fun hex(s: String) = ByteArray(s.length / 2) {
        s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private fun be32(v: Int) = ByteBuffer.allocate(4)
        .order(ByteOrder.BIG_ENDIAN).putInt(v).array()

    private val mac = hex("ac1518197082")
    private val random = 0x7473001c

    @Test fun searchFrameMatchesOfficial() {
        val plain = be32(0x5a5aa5a5) + be32(509) + be32(random) +
            be32(1765890000)
        val enc = Provisioning.encrypt(
            Provisioning.initialKey(mac), Provisioning.SEARCH_IV, plain)
        assertEquals(
            "23d15a50000010000020bcd2b062fec80bcb6561c2068b8a4f173b" +
                "8e8d1e0cb670207562ed2b860e750d",
            Provisioning.frame(0x50, 0, 0x1000, enc).hex())
    }

    @Test fun bondFrameMatchesOfficial() {
        // 8B plain + standard PKCS#7 pad 8 = 16B payload, 26B frame.
        // The old "+16 pad" produced a 42B frame the bulb rejected
        // with LE_CMD_ACK result=3.
        val enc = Provisioning.encrypt(
            Provisioning.sessionKey(mac, random), Provisioning.SESSION_IV,
            be32(0x5a5aa5a5) + be32(0))
        assertEquals(16, enc.size)
        assertEquals(
            "aa6b5a50000110020010619d84b5f6e62550db7c8e4a75ce4f5d",
            Provisioning.frame(0x50, 1, 0x1002, enc).hex())
    }
}
