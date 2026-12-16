package dev.imifun.leprocontroller

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * BLE Wi-Fi provisioning for Lepro bulbs (new protocol, control=3 /
 * advertisement versionCode > 1), reverse-engineered from the official
 * Lepro app com.lepro.home v1.0.9.270. See README "Wi-Fi設定".
 *
 * Flow: BLE scan (A501 + manufacturer data) -> GATT A502/A503 ->
 * cmd 0x1000 device info (initial key from MAC) -> 0x1002 bond ->
 * cloud POST /device/bind -> POST /device/wifi/set ->
 * 0x1008 Wi-Fi/MQTT JSON -> poll 0x100a state until 49 (MQTT up).
 * No server-issued keys: session key = MAC tail + app-chosen random.
 */
object Provisioning {
    val SERVICE_UUID: UUID = UUID.fromString("1e2aa501-7292-4263-a8f1-be907f039a1f")
    val WRITE_UUID: UUID = UUID.fromString("1e2aa502-7292-4263-a8f1-be907f039a1f")
    val NOTIFY_UUID: UUID = UUID.fromString("1e2aa503-7292-4263-a8f1-be907f039a1f")
    private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private const val COMPANY_ID = 0x504C

    // Constants from libiot-core.so .rodata (init_msg: template at
    // 0x4cbba, search IV 0x4cbca, session IV 0x4cbda). v1.5-v1.7 used
    // bytes 0x1000 earlier in the file by mistake, so the bulb could
    // not decrypt cmd 0x1000 and replied LE_CMD_ACK (0xaaaa) result=3;
    // that captured ACK decrypts to 00000003 with these constants
    // (initial key + session IV), which is how the error was found.
    private val KEY_TEMPLATE = hex("34aeb43522130ecff4d2525e6c290bf9")
    internal val SEARCH_IV = hex("2c7eefe2947e635de09c73bd32edf3e3")
    internal val SESSION_IV = hex("50e23b111cc0ae8731f5f3e773abc476")

    private fun hex(s: String) = ByteArray(s.length / 2) {
        s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    data class Found(val device: BluetoothDevice, val name: String?,
                     val rssi: Int, val mac: String, val pid: Int?,
                     val versionCode: Int, val cipher: Int, val isBond: Boolean)

    @SuppressLint("MissingPermission")
    fun scan(context: Context, seconds: Long,
             onFound: (Found) -> Unit): String? {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE)
                as? BluetoothManager ?: return "Bluetoothが使えません"
        val adapter = manager.adapter ?: return "Bluetoothが使えません"
        if (!adapter.isEnabled) return "BluetoothをONにしてください"
        val scanner = adapter.bluetoothLeScanner
            ?: return "BLEスキャンが使えません"
        val seen = mutableSetOf<String>()
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, result: ScanResult) {
                if (result.rssi < -85) return
                val record = result.scanRecord ?: return
                val mfr = record.manufacturerSpecificData
                var data: ByteArray? = null
                for (i in 0 until mfr.size()) {
                    if (mfr.keyAt(i) == COMPANY_ID) { data = mfr.valueAt(i); break }
                }
                val d = data ?: return
                if (d.size < 10) return
                val flags = d[0].toInt() and 0xFF
                val versionRaw = d[1].toInt() and 0xFF
                // BCD-like: 0x10 -> 10
                val versionCode = "%02x".format(versionRaw).toIntOrNull() ?: versionRaw
                val cipher = d[2].toInt() and 0xFF
                val macBytes = d.copyOfRange(3, 9)
                val mac = macBytes.joinToString(":") { "%02X".format(it) }
                if (!seen.add(mac)) return
                val pid = if (versionCode > 1 && d.size >= 13)
                    ByteBuffer.wrap(d, 9, 4).order(ByteOrder.BIG_ENDIAN).int
                else null
                val name = record.deviceName
                    ?: try { result.device.name } catch (e: Exception) { null }
                onFound(Found(result.device, name, result.rssi, mac, pid,
                    versionCode, cipher, flags and 0x80 != 0))
            }
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        return try {
            scanner.startScan(null, settings, callback)
            Thread.sleep(seconds * 1000)
            scanner.stopScan(callback)
            null
        } catch (e: SecurityException) {
            "Bluetoothの権限が許可されていません"
        } catch (e: Exception) {
            e.message ?: "スキャンに失敗しました"
        }
    }

    // ------------------------------------------------------------ crypto
    internal fun initialKey(mac: ByteArray): ByteArray =
        mac.copyOfRange(3, 6) + KEY_TEMPLATE.copyOfRange(3, 16)

    internal fun sessionKey(mac: ByteArray, random: Int): ByteArray {
        val randBE = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
            .putInt(random).array()
        return mac.copyOfRange(3, 6) + randBE + KEY_TEMPLATE.copyOfRange(7, 16)
    }

    /**
     * AES-128-CBC with standard PKCS#7 padding.
     * v1.5-v1.9 added 16 to the pad length; that only coincides with
     * PKCS#7 when the plaintext is a multiple of 16 (cmd 0x1000, 16B),
     * so the handshake worked but bond (8B) and Wi-Fi JSON were
     * rejected with ACK result=3. Executing libiot-core.so under
     * Unicorn (init_msg/searchDeviceInfo/requestBond) produces a
     * 26B bond frame (16B payload = 8B plain + 8B pad), proving
     * standard PKCS#7. See ProvisioningTest vectors.
     */
    internal fun encrypt(key: ByteArray, iv: ByteArray, plain: ByteArray): ByteArray {
        val padLen = 16 - plain.size % 16
        val padded = plain + ByteArray(padLen) { padLen.toByte() }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"),
            IvParameterSpec(iv))
        return cipher.doFinal(padded)
    }

    private fun decrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray? {
        if (data.isEmpty() || data.size % 16 != 0) return null
        return try {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
                IvParameterSpec(iv))
            val plain = cipher.doFinal(data)
            val padLen = plain.last().toInt() and 0xFF
            // Standard PKCS#7 both ways (captured 0xaaaa ACK:
            // 4B result + 12B pad); accept any consistent pad length.
            if (padLen < 1 || padLen > plain.size) return null
            for (i in plain.size - padLen until plain.size)
                if ((plain[i].toInt() and 0xFF) != padLen) return null
            plain.copyOfRange(0, plain.size - padLen)
        } catch (e: Exception) { null }
    }

    // ------------------------------------------------------------ framing
    private val CRC_TABLE = IntArray(256) { i ->
        var crc = i
        repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xA001 else crc ushr 1 }
        crc
    }

    private fun crc16(data: ByteArray, offset: Int, length: Int): Int {
        var crc = 0
        for (i in offset until offset + length)
            crc = CRC_TABLE[(crc xor data[i].toInt()) and 0xFF] xor (crc ushr 8)
        return crc and 0xFFFF
    }

    internal fun frame(type: Int, sn: Int, cmdOrTotal: Int,
                      payload: ByteArray): ByteArray {
        val out = ByteArray(10 + payload.size)
        out[2] = 0x5A; out[3] = type.toByte()
        out[4] = (sn ushr 8).toByte(); out[5] = sn.toByte()
        out[6] = (cmdOrTotal ushr 8).toByte(); out[7] = cmdOrTotal.toByte()
        out[8] = (payload.size ushr 8).toByte(); out[9] = payload.size.toByte()
        payload.copyInto(out, 10)
        val crc = crc16(out, 2, out.size - 2)
        out[0] = (crc ushr 8).toByte(); out[1] = crc.toByte()
        return out
    }

    /** Split encrypted payload into frames; returns frames to last sn. */
    private fun fragment(cmd: Int, encrypted: ByteArray, mtu: Int,
                         startSn: Int): Pair<List<ByteArray>, Int> {
        // ATT payload is mtu-3; frame header takes 10 of those bytes.
        val capacity = maxOf(1, mtu - 13)
        if (encrypted.size <= capacity)
            return listOf(frame(0x50, startSn, cmd, encrypted)) to startSn
        val chunks = encrypted.toList().chunked(capacity)
            .map { bytesOf(it) }
        val frames = chunks.mapIndexed { i, chunk ->
            val type = when (i) { 0 -> 0x51; chunks.lastIndex -> 0x53; else -> 0x52 }
            val cmdField = if (i == 0) encrypted.size else cmd
            frame(type, startSn + i, cmdField, chunk)
        }
        return frames to (startSn + chunks.lastIndex)
    }


    data class Response(val cmd: Int, val ackSn: Int, val plain: ByteArray)

    /** Blocking GATT session; call from a background thread. */
    class Session(private val context: Context, private val found: Found,
                  private val onLog: (String) -> Unit = {}) {
        private fun log(msg: String) { try { onLog(msg) } catch (_: Exception) { } }
        private fun hexHead(b: ByteArray, n: Int = 16) =
            b.take(n).joinToString("") { "%02x".format(it) } +
                if (b.size > n) "…" else ""
        @Volatile var initialKeyBytes: ByteArray? = null
        @Volatile private var gatt: BluetoothGatt? = null
        @Volatile private var writeChar: BluetoothGattCharacteristic? = null
        @Volatile var connected = false
        @Volatile var mtu = 23
        private var sn = 0
        private val connectLatch = CountDownLatch(1)
        private val serviceLatch = CountDownLatch(1)
        private val mtuLatch = CountDownLatch(1)
        @Volatile private var descLatch = CountDownLatch(1)
        @Volatile private var descReadLatch = CountDownLatch(1)
        @Volatile private var descReadValue: ByteArray? = null
        private val writeLatch = AtomicReference<CountDownLatch?>()
        val responses = LinkedBlockingQueue<Response>()
        @Volatile var lastAckResult: Int? = null
        @Volatile var sessionKeyBytes: ByteArray? = null
        private val rxBuffer = mutableListOf<Byte>()
        private var fragTotal = -1
        private var fragData = mutableListOf<Byte>()

        private val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int,
                                                 newState: Int) {
                log("GATT状態: status=$status newState=$newState")
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    connected = true; connectLatch.countDown()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    connected = false; connectLatch.countDown()
                }
            }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                log("サービス探索: status=$status")
                writeChar = g.getService(SERVICE_UUID)
                    ?.getCharacteristic(WRITE_UUID)
                serviceLatch.countDown()
            }
            override fun onMtuChanged(g: BluetoothGatt, mtuValue: Int,
                                      status: Int) {
                log("MTU変更: mtu=$mtuValue status=$status")
                mtu = mtuValue; mtuLatch.countDown()
            }
            @Volatile var descStatus = -1
            override fun onDescriptorWrite(g: BluetoothGatt,
                                           d: BluetoothGattDescriptor,
                                           status: Int) {
                log("CCCD書き込み完了: status=$status")
                descStatus = status; descLatch.countDown() }
            @Deprecated("deprecated in API 33")
            override fun onDescriptorRead(g: BluetoothGatt,
                                          d: BluetoothGattDescriptor,
                                          status: Int) {
                @Suppress("DEPRECATION") onDescRead(status, d.value) }
            override fun onDescriptorRead(g: BluetoothGatt,
                                          d: BluetoothGattDescriptor,
                                          status: Int, value: ByteArray) {
                onDescRead(status, value) }
            private fun onDescRead(status: Int, value: ByteArray?) {
                log("CCCD読み戻し: status=$status value=" +
                    (value?.joinToString("") { "%02x".format(it) } ?: "null"))
                descReadValue = value; descReadLatch.countDown() }
            override fun onCharacteristicWrite(g: BluetoothGatt,
                                               c: BluetoothGattCharacteristic,
                                               status: Int) {
                log("書き込み完了コールバック: status=$status")
                writeLatch.get()?.countDown() }
            @Deprecated("deprecated in API 33")
            override fun onCharacteristicChanged(g: BluetoothGatt,
                                                 c: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION") onNotify(c.value ?: return) }
            override fun onCharacteristicChanged(g: BluetoothGatt,
                                                 c: BluetoothGattCharacteristic,
                                                 value: ByteArray) { onNotify(value) }
        }

        @SuppressLint("MissingPermission")
        fun connect(): String? {
            log("接続先: BLEアドレス=${found.device.address} 広告MAC=${found.mac} cipher=${found.cipher}")
            gatt = if (Build.VERSION.SDK_INT >= 26)
                found.device.connectGatt(context, false, callback,
                    BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M)
            else found.device.connectGatt(context, false, callback,
                    BluetoothDevice.TRANSPORT_LE)
                ?: return "BLE接続を開始できませんでした"
            if (!connectLatch.await(15, TimeUnit.SECONDS) || !connected)
                return "電球にBLE接続できませんでした（青く点滅しているか確認）"
            gatt?.requestMtu(512)
            mtuLatch.await(5, TimeUnit.SECONDS)
            if (gatt?.discoverServices() != true)
                return "BLEサービス探索に失敗しました"
            if (!serviceLatch.await(10, TimeUnit.SECONDS))
                return "BLEサービス探索がタイムアウトしました"
            val svc = gatt?.getService(SERVICE_UUID)
                ?: return "LeproのBLEサービスが見つかりませんでした"
            writeChar = svc.getCharacteristic(WRITE_UUID)
                ?: return "LeproのBLE書き込み特性が見つかりませんでした"
            val notifyChar = svc.getCharacteristic(NOTIFY_UUID)
                ?: return "LeproのBLE通知特性が見つかりませんでした"
            log("特性: A502 properties=0x${writeChar!!.properties.toString(16)} " +
                "A503 properties=0x${notifyChar.properties.toString(16)}")
            // Official app writes CCCD, reads it back and verifies 01 00,
            // retrying the whole enable-notification step on mismatch.
            // A silently-failed CCCD write = bulb replies never arrive,
            // which matches the observed 0x1000 timeout.
            val desc = notifyChar.getDescriptor(CCCD)
                ?: return "通知用CCCDが見つかりませんでした"
            var notifyOk = false
            for (attempt in 1..3) {
                val local = gatt?.setCharacteristicNotification(notifyChar, true)
                descLatch = CountDownLatch(1)
                val writeResult: Any? = if (Build.VERSION.SDK_INT >= 33) {
                    gatt?.writeDescriptor(desc,
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION") gatt?.writeDescriptor(desc)
                }
                log("通知有効化 試行$attempt: local=$local writeDescriptor=$writeResult")
                if (!descLatch.await(5, TimeUnit.SECONDS)) {
                    log("CCCD書き込みコールバックなし（5秒）"); continue }
                if (callback.descStatus != 0) continue
                descReadLatch = CountDownLatch(1); descReadValue = null
                val readResult = gatt?.readDescriptor(desc)
                log("CCCD読み戻し開始: $readResult")
                if (!descReadLatch.await(5, TimeUnit.SECONDS)) {
                    log("CCCD読み戻しコールバックなし（5秒）"); continue }
                val v = descReadValue
                if (v != null && v.size >= 2 &&
                    v[0] == 1.toByte() && v[1] == 0.toByte()) {
                    notifyOk = true; break }
                log("CCCD値が不正のため再試行します")
                Thread.sleep(300)
            }
            if (!notifyOk)
                return "通知を有効化できませんでした（CCCD確認失敗）。" +
                    "上のログのstatus値を送ってください"
            log("通知有効化OK")
            Thread.sleep(300)
            try {
                gatt?.requestConnectionPriority(
                    BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            } catch (e: Exception) { }
            return null
        }

        @SuppressLint("MissingPermission")
        private fun writeRaw(data: ByteArray): Boolean {
            val g = gatt ?: return false
            val c = writeChar ?: return false
            log("送信フレーム ${data.size}B: ${hexHead(data, 42)}")
            // Retry only on immediate rejection, like the official app.
            // Resending the identical frame (same sn) just because the
            // write callback is slow can make the bulb drop it as a
            // duplicate, so an accepted write counts as sent.
            for (attempt in 1..3) {
                val latch = CountDownLatch(1); writeLatch.set(latch)
                val result: Any? = if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(c, data,
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                } else {
                    @Suppress("DEPRECATION") c.value = data
                    c.writeType =
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    @Suppress("DEPRECATION") g.writeCharacteristic(c)
                }
                val accepted = result == 0 || result == true
                log("writeCharacteristic 試行$attempt: result=$result")
                if (accepted) {
                    if (!latch.await(1, TimeUnit.SECONDS))
                        log("書き込みコールバックなし（送信済みとして続行）")
                    return true
                }
                Thread.sleep(200)
            }
            // Fallback: some stacks reject NO_RESPONSE if the
            // characteristic only advertises WRITE.
            log("NO_RESPONSEが拒否されたためWRITE_TYPE_DEFAULTで再送")
            val latch = CountDownLatch(1); writeLatch.set(latch)
            val result: Any? = if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, data,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            } else {
                @Suppress("DEPRECATION") c.value = data
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION") g.writeCharacteristic(c)
            }
            log("writeCharacteristic(DEFAULT): result=$result")
            if (result == 0 || result == true) {
                latch.await(3, TimeUnit.SECONDS); return true }
            return false
        }

        /** Send command, wait for cmd+1 response. Null on timeout. */
        fun command(cmd: Int, plain: ByteArray, key: ByteArray,
                    iv: ByteArray, timeoutSec: Long = 10): Response? {
            lastAckResult = null
            val encrypted = encrypt(key, iv, plain)
            val (frames, lastSn) = fragment(cmd, encrypted, mtu, sn)
            sn = (lastSn + 1) and 0xFFFF
            for (f in frames) {
                if (!writeRaw(f))
                    log("書き込み失敗（cmd=0x${cmd.toString(16)}）。応答待ちは続行します")
            }
            val deadline = System.currentTimeMillis() + timeoutSec * 1000
            while (System.currentTimeMillis() < deadline) {
                val wait = deadline - System.currentTimeMillis()
                val r = responses.poll(wait, TimeUnit.MILLISECONDS) ?: break
                if (r.cmd == cmd + 1) return r
                if (r.cmd == 0xaaaa && r.plain.size >= 4 &&
                    readBe32(r.plain, 0) != 0) {
                    lastAckResult = readBe32(r.plain, 0)
                    log("電球がACKエラーで拒否しました (cmd=0x${cmd.toString(16)} " +
                        "result=${readBe32(r.plain, 0)})")
                    return null
                }
                // async reports (0x2100 etc.) are ignored here
            }
            return null
        }

        fun sessionCommand(cmd: Int, plain: ByteArray,
                           timeoutSec: Long = 10): Response? {
            val key = sessionKeyBytes ?: return null
            return command(cmd, plain, key, SESSION_IV, timeoutSec)
        }

        private fun onNotify(data: ByteArray) {
            log("通知受信 ${data.size}B: ${hexHead(data, 42)}")
            synchronized(rxBuffer) {
                data.forEach { rxBuffer.add(it) }
                while (true) {
                    // resync to magic
                    var start = -1
                    for (i in 0 until rxBuffer.size - 2) {
                        if (rxBuffer[i] == 0x5A.toByte() &&
                            (rxBuffer[i + 1].toInt() and 0xFF) in 0x50..0x54) {
                            start = i - 2; break }
                    }
                    if (start < 0) {
                        if (rxBuffer.size > 4)
                            repeat(rxBuffer.size - 4) { rxBuffer.removeAt(0) }
                        return
                    }
                    if (start > 0) repeat(start) { rxBuffer.removeAt(0) }
                    if (rxBuffer.size < 10) return
                    val payloadLen = ((rxBuffer[8].toInt() and 0xFF) shl 8) or
                        (rxBuffer[9].toInt() and 0xFF)
                    if (rxBuffer.size < 10 + payloadLen) return
                    val frameBytes = ByteArray(10 + payloadLen) { rxBuffer[it] }
                    repeat(10 + payloadLen) { rxBuffer.removeAt(0) }
                    val expectedCrc = ((frameBytes[0].toInt() and 0xFF) shl 8) or
                        (frameBytes[1].toInt() and 0xFF)
                    if (crc16(frameBytes, 2, frameBytes.size - 2) != expectedCrc) {
                        log("CRC不一致フレームを破棄: ${hexHead(frameBytes, 16)}")
                        continue }
                    handleFrame(frameBytes)
                }
            }
        }

        private fun handleFrame(f: ByteArray) {
            val type = f[3].toInt() and 0xFF
            val ackSn = ((f[4].toInt() and 0xFF) shl 8) or (f[5].toInt() and 0xFF)
            val cmdField = ((f[6].toInt() and 0xFF) shl 8) or (f[7].toInt() and 0xFF)
            val payload = f.copyOfRange(10, f.size)
            when (type) {
                0x51 -> { fragTotal = cmdField; fragData = payload.toMutableList() }
                0x52 -> payload.forEach { fragData.add(it) }
                0x53 -> {
                    payload.forEach { fragData.add(it) }
                    val all = ByteArray(fragData.size) { fragData[it] }
                    fragTotal = -1; fragData = mutableListOf()
                    emit(cmdField, ackSn, all)
                }
                else -> emit(cmdField, ackSn, payload)
            }
        }

        private fun emit(cmd: Int, ackSn: Int, encrypted: ByteArray) {
            val key = sessionKeyBytes ?: return
            var plain = decrypt(key, SESSION_IV, encrypted)
            if (plain == null) {
                // Before the 0x1000 handshake succeeds the bulb has no
                // session key yet and encrypts ACKs with the initial
                // key + session IV (verified on a captured 0xaaaa).
                val ik = initialKeyBytes
                if (ik != null) {
                    plain = decrypt(ik, SESSION_IV, encrypted)
                        ?: decrypt(ik, SEARCH_IV, encrypted)
                }
                if (plain != null)
                    log("応答は初期鍵で復号できました (cmd=0x${cmd.toString(16)})")
            }
            if (plain != null && cmd == 0xaaaa) {
                val result = if (plain.size >= 4) readBe32(plain, 0) else -1
                log("電球ACK (LE_CMD_ACK): ackSn=$ackSn result=$result" +
                    if (result == 3) "（電球がコマンドを復号/検証できませんでした）" else "")
            }
            if (plain == null) {
                log("応答を復号できませんでした (cmd=0x${cmd.toString(16)} " +
                    "ackSn=$ackSn ${encrypted.size}B: ${hexHead(encrypted, 32)})")
                return
            }
            log("応答受信 cmd=0x${cmd.toString(16)} ackSn=$ackSn plain=${plain.size}B")
            responses.offer(Response(cmd, ackSn, plain))
        }

        @SuppressLint("MissingPermission")
        fun close() {
            try { gatt?.disconnect() } catch (e: Exception) { }
            try { gatt?.close() } catch (e: Exception) { }
            gatt = null; connected = false
        }
    }

    private fun bytesOf(list: List<Byte>): ByteArray {
        val out = ByteArray(list.size)
        list.forEachIndexed { i, b -> out[i] = b }; return out
    }

    private fun macBytes(mac: String): ByteArray =
        bytesOf(mac.split(":").map { it.toInt(16).toByte() })


    private fun be32(v: Int): ByteArray = ByteBuffer.allocate(4)
        .order(ByteOrder.BIG_ENDIAN).putInt(v).array()

    private fun readBe32(b: ByteArray, off: Int): Int =
        ByteBuffer.wrap(b, off, 4).order(ByteOrder.BIG_ENDIAN).int

    /**
     * Full provisioning. Returns a Japanese result message.
     * Does not unbind/reset anything on failure except rolling back the
     * device bond if the cloud bind fails (mirrors official app).
     */
    fun provision(context: Context, found: Found, ssid: String,
                  password: String, onProgress: (String) -> Unit): String {
        if (found.versionCode <= 1)
            return "⚠ この電球は旧方式（versionCode=${found.versionCode}）で、" +
                "まだ対応できていません。公式アプリで設定してください"
        val mac = macBytes(found.mac)
        val session = Session(context, found, onProgress)
        try {
            onProgress("電球にBLE接続中…")
            session.connect()?.let { return "⚠ $it" }

            // Handshake: choose session random, send with initial key.
            // Official app uses libc rand(): non-negative 31-bit.
            val random = SecureRandom().nextInt() and 0x7FFFFFFF
            session.sessionKeyBytes = sessionKey(mac, random)
            session.initialKeyBytes = initialKey(mac)
            val plain = be32(0x5a5aa5a5) + be32(session.mtu - 3) +
                be32(random) + be32((System.currentTimeMillis() / 1000).toInt())
            onProgress("デバイス情報を取得中… (MTU=${session.mtu})")
            var infoResp = session.command(0x1000, plain, initialKey(mac),
                SEARCH_IV)
            if (infoResp == null) {
                Thread.sleep(1000)
                infoResp = session.command(0x1000, plain, initialKey(mac),
                    SEARCH_IV)
            }
            if (infoResp == null) return "⚠ [手順: デバイス情報取得 cmd=0x1000] " +
                "応答がありませんでした（MTU=${session.mtu}）。" +
                "ペアリングモードで青く点滅しているか、スマホを電球に近づけて確認してください"
            val info = infoResp.plain
            if (info.size < 66) return "⚠ デバイス情報が短すぎます（${info.size}B）"
            // did/pid are unsigned 32-bit (v1.8 showed did negative).
            val pid = readBe32(info, 4).toLong() and 0xFFFFFFFFL
            val did = readBe32(info, 8).toLong() and 0xFFFFFFFFL
            onProgress("デバイス情報: verCode=${info[0].toInt() and 0xFF} " +
                "state=${info[1].toInt() and 0xFF} " +
                "flag=${info[2].toInt() and 1} cap=${(info[2].toInt() and 0xFF) ushr 1} " +
                "wifiChan=${info[3].toInt() and 0xFF} pid=$pid did=$did " +
                "runtime=${readBe32(info, 12)} mtu=${readBe32(info, 16)} " +
                "bleRssi=${info[20].toInt()} wifiRssi=${info[21].toInt()} " +
                "scanIsBond=${found.isBond} cipher=${found.cipher}")
            onProgress("セッション鍵: MAC末尾3B+乱数(BE)+テンプレート[7..] " +
                "(乱数下位16bit=0x${(random and 0xFFFF).toString(16)})")
            val count = info[65].toInt() and 0xFF
            fun ver(off: Int) = if (info.size >= off + 3)
                "${info[off].toInt() and 0xFF}.${info[off + 1].toInt() and 0xFF}." +
                    "${info[off + 2].toInt() and 0xFF}" else "0.0.0"
            val fw = ver(66); val hw = ver(69)
            val mcuVersions = (0 until minOf(count, 3)).joinToString(",") { i ->
                "%02d_%s".format(i, ver(66 + 6 * i)) }

            val devState = info[1].toInt() and 0xFF
            onProgress("電球をbond中… (did=$did pid=$pid)")
            // Bond: session key + session IV, plain magic+0 (8B).
            // With standard PKCS#7 this is a 16B payload / 26B frame,
            // byte-identical to libiot-core.so requestBond output.
            val bondPlain = be32(0x5a5aa5a5) + be32(0)
            var bondOk = false
            var alreadyBonded = false
            val bondResp = session.sessionCommand(0x1002, bondPlain)
            if (bondResp != null) {
                val bondResult = if (bondResp.plain.size >= 4)
                    readBe32(bondResp.plain, 0) else -1
                onProgress("bond結果: result=$bondResult")
                bondOk = bondResult == 0 || bondResult == 10
                if (bondResult == 7) {
                    // Observed on a bulb with scanIsBond=true and
                    // state=49 (MQTT up): the bulb decrypts fine and
                    // answers 0x1003, but refuses to bond again.
                    // The official app filters isBond=true devices out
                    // of the add-device scan entirely, i.e. result=7
                    // means "already bonded/configured", not a crypto
                    // failure. If it is bonded to this account, cloud
                    // bind + Wi-Fi send will succeed, so proceed; if
                    // it belongs to another account those steps fail
                    // and we show reset guidance instead.
                    alreadyBonded = true
                    onProgress("bond result=7: 既にbond済みの電球です" +
                        "（scanIsBond=${found.isBond} state=$devState）。" +
                        "このアカウントの電球ならそのまま設定できるので、" +
                        "クラウド登録とWi-Fi送信を試します")
                } else if (!bondOk)
                    return "⚠ [手順: bond cmd=0x1002] 電球が拒否しました" +
                        "（result=$bondResult, did=$did pid=$pid）"
            } else {
                return "⚠ [手順: bond cmd=0x1002] 応答がありませんでした" +
                    "（ACK result=${session.lastAckResult}, did=$did pid=$pid）"
            }

            onProgress("クラウドに登録中…")
            val fid = LeproClient.primaryFid()
            val bind = try {
                LeproClient.apiRequest("POST", "/device/bind", mapOf(
                    "did" to did.toString(), "mac" to found.mac,
                    "fid" to fid, "pid" to pid.toString(),
                    "fwVersion" to fw, "hwVersion" to hw,
                    "timestamp" to (System.currentTimeMillis() / 1000).toString(),
                    "mcuVersions" to mcuVersions))
            } catch (e: Exception) {
                // Roll back device bond like the official app, but
                // only if our bond actually succeeded. Never unbind
                // a pre-existing bond (alreadyBonded) on failure.
                if (bondOk) try {
                    session.sessionCommand(0x1004, be32(0x5a5aa5a5) + be32(0))
                } catch (_: Exception) { }
                if (alreadyBonded)
                    return "⚠ [手順: クラウド登録 /device/bind] 既にbond済み" +
                        "（bond result=7）の電球をこのアカウントに登録できませんでした: " +
                        "${e.message} (did=$did pid=$pid)。" +
                        "別のアカウントに紐付いている可能性があります。" +
                        "設定し直す場合は電球をリセットしてください：" +
                        "壁スイッチを約2秒間隔でOFF→ONを4回、青く点滅したら" +
                        "もう一度スキャンからやり直してください"
                return "⚠ [手順: クラウド登録 /device/bind] 失敗しました: ${e.message} (did=$did pid=$pid)"
            }
            val mqtt = bind.optJSONObject("mqtt")
                ?: return "⚠ [手順: クラウド登録] 登録応答にMQTT情報がありませんでした"
            // Official app uses RegionEntity.apiDeviceHost as domain and
            // strips "https://<apiDeviceHost>/" from root/cert URLs.
            // Fall back to the root URL's own host, then bind domain.
            val rootUrl = mqtt.optString("root")
            val certUrl = mqtt.optString("cert")
            fun urlHost(v: String): String? = try {
                java.net.URL(v).host.ifEmpty { null } } catch (e: Exception) { null }
            val domain = LeproClient.fetchApiDeviceHost()
                ?: urlHost(rootUrl) ?: urlHost(certUrl)
                ?: bind.optString("domain").ifEmpty { LeproClient.apiHost ?: "" }
            onProgress("クラウド登録OK (domain=$domain)")
            fun stripPrefix(v: String): String {
                val prefix = "https://$domain/"
                if (domain.isNotEmpty() && v.startsWith(prefix))
                    return v.removePrefix(prefix)
                // Generic: strip scheme+host, keep path suffix.
                val h = urlHost(v)
                if (h != null) {
                    val p = "https://$h/"
                    if (v.startsWith(p)) return v.removePrefix(p)
                }
                return v
            }

            onProgress("Wi-Fi設定を有効化中…")
            try {
                LeproClient.apiRequest("POST", "/device/wifi/set", mapOf(
                    "fid" to fid, "did" to did.toString(),
                    "timestamp" to (System.currentTimeMillis() / 1000).toString()),
                    allowEmpty = true)
            } catch (e: Exception) {
                Thread.sleep(3000)
                try {
                    LeproClient.apiRequest("POST", "/device/wifi/set", mapOf(
                        "fid" to fid, "did" to did.toString(),
                        "timestamp" to (System.currentTimeMillis() / 1000).toString()),
                        allowEmpty = true)
                } catch (_: Exception) { /* proceed; device may still accept */ }
            }

            val json = JSONObject()
                .put("domain", domain)
                .put("domain_wss", domain)
                .put("root", stripPrefix(rootUrl))
                .put("cert", stripPrefix(certUrl))
                .put("host", mqtt.optString("host"))
                // Official JSON has port as a STRING (Gson data class).
                .put("port", mqtt.optString("port").ifEmpty {
                    mqtt.optInt("port").toString() })
                .put("ssid", ssid)
                .put("pass", password)
            onProgress("Wi-Fi情報を電球へ送信中…")
            val wifiResp = session.sessionCommand(0x1008,
                (json.toString() + "\u0000").toByteArray(Charsets.UTF_8),
                timeoutSec = 15)
                ?: return "⚠ [手順: Wi-Fi情報送信 cmd=0x1008] 応答がありませんでした (domain=$domain)" +
                    if (alreadyBonded) "。既にbond済み（bond result=7）のため" +
                        "受け付けられていない可能性があります。電球をリセット" +
                        "（壁スイッチを約2秒間隔でOFF→ONを4回、青く点滅）してから" +
                        "やり直してください" else ""
            val wifiResult = if (wifiResp.plain.size >= 4)
                readBe32(wifiResp.plain, 0) else -1
            onProgress("Wi-Fi情報送信結果: result=$wifiResult")
            if (wifiResult != 0)
                return "⚠ [手順: Wi-Fi情報送信] 電球が拒否しました（result=$wifiResult, domain=$domain）" +
                    if (alreadyBonded) "。既にbond済み（bond result=7）の電球は" +
                        "Wi-Fi設定を受け付けない場合があります。電球をリセット" +
                        "（壁スイッチを約2秒間隔でOFF→ONを4回、青く点滅）してから" +
                        "やり直してください" else ""

            onProgress("電球がWi-Fiに接続するのを待っています…")
            val deadline = System.currentTimeMillis() + 90_000
            var lastState = -1
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(5000)
                val st = session.sessionCommand(0x100a, ByteArray(4),
                    timeoutSec = 5) ?: continue
                if (st.plain.size >= 4) lastState = readBe32(st.plain, 0)
                onProgress(when (lastState) {
                    44 -> "ルーターに接続中…"
                    45 -> "ルーター接続済み、クラウド接続待ち…"
                    in 46..48 -> "クラウドに接続中…（state=$lastState）"
                    49 -> "MQTT接続済み！"
                    else -> "接続待ち…（state=$lastState）"
                })
                if (lastState == 49) break
            }
            if (lastState != 49)
                return "⚠ [手順: 接続確認] Wi-Fi情報は送れましたが、接続完了を" +
                    "確認できませんでした（state=$lastState, domain=$domain）。" +
                    "state 44=ルーター接続中 / 45=ルーター接続済み / 46-48=クラウド接続中。" +
                    "SSID/パスワードと2.4GHz帯か確認してください"

            onProgress("デバイス一覧を更新中…")
            repeat(6) {
                val dids = try { LeproClient.refreshDevices() }
                    catch (e: Exception) { emptyList() }
                if (did.toString() in dids)
                    return "✅ 設定完了！電球がアカウントに追加されました。" +
                        "戻って操作できるか確認してください"
                Thread.sleep(3000)
            }
            return "✅ 電球はMQTT接続まで完了しました。デバイス一覧への反映が" +
                "遅れている場合は、少し待って状態更新してください"
        } catch (e: Exception) {
            return "⚠ 失敗しました: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            session.close()
        }
    }
}
