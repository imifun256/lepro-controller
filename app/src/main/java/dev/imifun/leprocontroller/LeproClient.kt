package dev.imifun.leprocontroller

import android.content.Context
import android.util.Base64
import android.util.Log
import org.eclipse.paho.client.mqttv3.*
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPrivateCrtKeySpec
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.*

class LeproException(message: String) : Exception(message)

data class Device(val did: String, val name: String, val series: String,
                  val fid: String = "")

/** REST + MQTT client, ported from the web client's app.py. */
object LeproClient {
    @Volatile var account: String? = null
    @Volatile var connected = false
    /** True while a (re)connect attempt is in flight (watchdog target). */
    @Volatile var connecting = false
    @Volatile var error: String? = null
    val devices = CopyOnWriteArrayList<Device>()
    val state = HashMap<String, JSONObject>()
    private var host: String? = null
    private var token: String? = null
    private var secret: String? = null
    @Volatile private var mqtt: MqttClient? = null
    @Volatile private var lastLoginAttempt = 0L
    @Volatile private var sessionGen = 0
    /** Set when the cloud tells us the session was taken over / expired;
     *  the supervisor then re-logs in with the stored credentials. */
    @Volatile private var authExpired = false
    @Volatile private var lastReloginAttempt = 0L
    @Volatile private var reloginBackoffMs = 60_000L
    private val supervisorRunning =
        java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var supervisorThread: Thread? = null
    /** Recent status transitions, newest last; shown in the UI so a
     *  screenshot is enough to diagnose a stuck connection. */
    val statusLog = CopyOnWriteArrayList<String>()
    @Volatile var lastTransition: String? = null
        private set

    private fun logStatus(msg: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.JAPAN)
            .format(java.util.Date())
        val line = "$t $msg"
        Log.i("LeproClient", line)
        lastTransition = line
        statusLog.add(line)
        while (statusLog.size > 30) statusLog.removeAt(0)
    }
    /** Retained so MQTT can be restarted after activity recreation /
     *  connection loss without a full re-login. */
    @Volatile private var mqttInfo: JSONObject? = null
    @Volatile private var appContext: Context? = null
    var onChange: (() -> Unit)? = null

    /**
     * All blocking Paho calls (connect/subscribe/publish/disconnect) run on
     * this single background thread. Never call them from the UI thread
     * (ANR when the connection stalls) nor from Paho callbacks: the sync
     * client's subscribe() waits for SUBACK, which is processed by the
     * same callback thread that delivers connectComplete, so subscribing
     * inside connectComplete deadlocks and state never arrives.
     * Queue is bounded; stale animation frames are dropped, not piled up.
     */
    private val mqttExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(32),
        { r -> Thread(r, "lepro-mqtt").apply { isDaemon = true } },
        { _, exec -> exec.queue.poll() /* drop oldest */ })

    private fun notifyChange() { onChange?.invoke() }

    // ------------------------------------------------------------ REST
    private fun headers(): Map<String, String> {
        val h = mutableMapOf(
            "App-Name" to Protocol.APP_NAME, "App-Version" to Protocol.APP_VERSION,
            "Platform" to "2", "Language" to "en", "Slanguage" to "en",
            "Timestamp" to (System.currentTimeMillis() / 1000).toString(),
            "User-Agent" to "LE/${Protocol.APP_VERSION} (lepro-client)")
        token?.let { h["Authorization"] = "Bearer $it"; h["token"] = it }
        return h
    }

    private fun request(method: String, path: String, data: Map<String, String>? = null,
                        redirected: Boolean = false, allowEmpty: Boolean = false): JSONObject {
        val conn = URL("https://$host$path").openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.requestMethod = method
        conn.connectTimeout = 20000; conn.readTimeout = 20000
        headers().forEach { (k, v) -> conn.setRequestProperty(k, v) }
        if (data != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            val body = data.entries.joinToString("&") {
                "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}" }
            conn.outputStream.use { it.write(body.toByteArray()) }
        }
        val status = conn.responseCode
        val stream = if (status >= 400) conn.errorStream else conn.inputStream
        val text = stream?.let { BufferedReader(InputStreamReader(it)).readText() } ?: ""
        val payload = try { JSONObject(text) } catch (e: Exception) {
            throw LeproException("Lepro API HTTP $status") }
        val code = payload.optInt("code", -9999)
        if (code == -100 && !redirected) { // vendor region migration
            val newHost = payload.optJSONObject("data")?.optString("apiHost")
            if (newHost in Protocol.REGIONS.values) {
                host = newHost; return request(method, path, data, true)
            }
            throw LeproException("Leproが未知のリージョンを返しました")
        }
        if (code != 0 || status >= 400) {
            val msg = payload.optString("msg", payload.optString("message", "")).take(120)
            if (code == -905) throw LeproException(
                "Lepro側の頻度制限（code=-905）にかかりました。数分待ってから、1回だけ再試行してください" +
                    if (msg.isNotEmpty()) "（API: $msg）" else "")
            if (status == 401 || code in listOf(-202, -203, -204, -205, -900, 401, 1001, 1002))
                throw LeproException(
                    "認証に失敗しました（メールアドレス／パスワード、または別端末でのログインを確認してください）" +
                        if (msg.isNotEmpty()) "（API: $msg）" else "")
            throw LeproException("Lepro APIエラー (code=$code, http=$status)" +
                if (msg.isNotEmpty()) ": $msg" else "")
        }
        val d = payload.opt("data")
        return when (d) {
            is JSONObject -> d
            is org.json.JSONArray -> JSONObject().put("list", d)
            else -> if (allowEmpty) JSONObject() else
                throw LeproException("Lepro APIの応答にデータがありません")
        }
    }

    private fun resolveRegion(account: String): String {
        host = Protocol.REGION_DISCOVERY_HOST
        val info = request("POST", "/user/region", mapOf(
            "account" to account,
            "timestamp" to (System.currentTimeMillis() / 1000).toString()))
        val apiHost = info.optString("apiHost")
        return Protocol.REGIONS.entries.firstOrNull { it.value == apiHost }?.key
            ?: throw LeproException("アカウントのリージョンを特定できませんでした")
    }

    fun login(context: Context, account: String, password: String, region: String?) {
        val wait = 20 - (System.currentTimeMillis() - lastLoginAttempt) / 1000
        if (lastLoginAttempt != 0L && wait > 0)
            throw LeproException("ログイン試行の間隔が短すぎます。あと${wait + 1}秒待ってください")
        lastLoginAttempt = System.currentTimeMillis()
        logout()
        val r = if (region in Protocol.REGIONS) region!! else resolveRegion(account)
        host = Protocol.REGIONS[r]
        val login = request("POST", "/user/login", mapOf(
            "platform" to "2", "account" to account, "password" to password,
            "mac" to Protocol.persistentMac(account),
            "timestamp" to (System.currentTimeMillis() / 1000).toString(),
            "language" to "en", "fcmToken" to ""))
        token = login.optString("token").ifEmpty { null }
        secret = login.optString("secret").ifEmpty { null }
        if (token == null || secret == null) throw LeproException("ログイン応答が不完全でした")
        val profile = request("GET", "/user/profile")
        val devs = fetchDevices()
        val mqttInfo = profile.optJSONObject("mqtt")
            ?: throw LeproException("プロフィールにMQTT情報がありませんでした")
        this.account = account
        devices.clear(); devices.addAll(devs)
        synchronized(state) { state.clear(); devs.forEach { state[it.did] = JSONObject() } }
        error = null
        authExpired = false
        this.mqttInfo = mqttInfo
        logStatus("ログイン成功、MQTT接続を開始")
        ensureConnected(context)
        notifyChange()
    }

    /** Authenticated cloud API call (provisioning bind etc.). */
    fun apiRequest(method: String, path: String,
                   data: Map<String, String>? = null,
                   allowEmpty: Boolean = false): JSONObject =
        request(method, path, data, allowEmpty = allowEmpty)

    val apiHost: String? get() = host

    /**
     * Device-facing API host (official app: RegionEntity.apiDeviceHost
     * from the /user/region response). Used as domain/domain_wss in the
     * provisioning Wi-Fi/MQTT JSON; root/cert URLs are under this host.
     * Returns null if unavailable (caller falls back).
     */
    fun fetchApiDeviceHost(): String? {
        val acct = account ?: return null
        val savedHost = host
        return try {
            host = Protocol.REGION_DISCOVERY_HOST
            val info = request("POST", "/user/region", mapOf(
                "account" to acct,
                "timestamp" to (System.currentTimeMillis() / 1000).toString()))
            info.optString("apiDeviceHost").ifEmpty { null }
        } catch (e: Exception) { null } finally { host = savedHost }
    }

    fun primaryFid(): String {
        val families = request("GET",
            "/family/list/timestamp/${System.currentTimeMillis() / 1000}")
        val list = families.optJSONArray("list")
            ?: throw LeproException("ファミリー情報が取得できませんでした")
        for (i in 0 until list.length()) {
            val fid = list.getJSONObject(i).optString("fid")
            if (fid.isNotEmpty()) return fid
        }
        throw LeproException("fidが取得できませんでした")
    }

    /** Re-fetch device list; returns dids. Used after provisioning. */
    fun refreshDevices(): List<String> {
        val devs = fetchDevices()
        devices.clear(); devices.addAll(devs)
        synchronized(state) {
            devs.forEach { if (!state.containsKey(it.did)) state[it.did] = JSONObject() }
        }
        notifyChange()
        return devs.map { it.did }
    }

    private fun fetchDevices(): List<Device> {
        val families = request("GET", "/family/list/timestamp/${System.currentTimeMillis() / 1000}")
        val out = LinkedHashMap<String, Device>()
        val list = families.optJSONArray("list") ?: return emptyList()
        for (i in 0 until list.length()) {
            val fid = list.getJSONObject(i).optString("fid"); if (fid.isEmpty()) continue
            val result = request("GET",
                "/v3/device/list/fid/$fid/timestamp/${System.currentTimeMillis() / 1000}")
            val devs = result.optJSONArray("list") ?: continue
            for (j in 0 until devs.length()) {
                val d = devs.getJSONObject(j)
                val did = d.optString("did"); if (did.isEmpty()) continue
                val name = listOf("friendlyName", "nickname", "deviceName", "devName", "name")
                    .firstNotNullOfOrNull { d.optString(it).trim().ifEmpty { null } }
                    ?: "Lepro Device"
                out[did] = Device(did, name,
                    d.optString("series", d.optString("pid", "")).trim().uppercase(),
                    fid)
            }
        }
        return out.values.toList()
    }

    /**
     * Rename a device in the Lepro cloud (official app:
     * PUT /device/info/did/{did}, form fields fid/name/timestamp;
     * verified against DeviceApi in the official APK). The new name
     * is visible in the official app too. Blocking: call off UI thread.
     */
    fun renameDevice(device: Device, newName: String) {
        val name = newName.trim()
        require(name.isNotEmpty()) { "名前を入力してください" }
        require(name.length <= 30) { "名前は30文字以内にしてください" }
        val fid = device.fid.ifEmpty { primaryFid() }
        request("PUT", "/device/info/did/${device.did}", mapOf(
            "fid" to fid, "name" to name,
            "timestamp" to (System.currentTimeMillis() / 1000).toString()),
            allowEmpty = true)
        refreshDevices()
    }

    fun logout() {
        // Disconnect can block for seconds on a stalled connection, so it
        // must not run on the caller's thread (logout button = UI thread).
        sessionGen++
        val client = mqtt
        mqtt = null; connected = false; connecting = false; mqttInfo = null
        authExpired = false; reloginBackoffMs = 60_000L
        token = null; secret = null
        account = null; devices.clear()
        supervisorThread?.interrupt()
        synchronized(state) { state.clear() }
        if (client != null) mqttExecutor.execute {
            try { client.disconnect(2000) } catch (e: Exception) { }
            try { client.close() } catch (e: Exception) { }
        }
    }

    // ------------------------------------------------------------ MQTT
    private fun fetchPem(value: String): String {
        if (!value.startsWith("http://") && !value.startsWith("https://")) return value
        val url = URL(value)
        val conn = url.openConnection() as HttpURLConnection
        // Authenticate only on the active API origin (same policy as web client).
        if (url.protocol == "https" && url.host == host)
            headers().forEach { (k, v) -> conn.setRequestProperty(k, v) }
        conn.connectTimeout = 10000; conn.readTimeout = 10000
        val text = BufferedReader(InputStreamReader(conn.inputStream)).readText()
        if (!text.contains("-----BEGIN")) throw LeproException("MQTT証明書データが不正です")
        return text
    }

    private fun parseCert(pem: String): X509Certificate =
        CertificateFactory.getInstance("X.509")
            .generateCertificate(pem.byteInputStream()) as X509Certificate

    /**
     * Parse unencrypted RSA private key PEM (bundled app key).
     * The bundled key is PKCS#1 ("BEGIN RSA PRIVATE KEY"); Android's
     * Conscrypt/OpenSSL cannot sign with a bare (modulus, exponent) key
     * (error:04000090:RSA routines:OPENSSL_internal:VALUE_MISSING), so all
     * CRT parameters must be passed via RSAPrivateCrtKeySpec.
     * PKCS#8 ("BEGIN PRIVATE KEY") is handled as a fallback.
     */
    private fun parseRsaKey(pem: String): PrivateKey {
        val b64 = pem.lines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("-----") && !it.contains(":") }
            .joinToString("")
        val der = Base64.decode(b64, Base64.DEFAULT)
        if (pem.contains("BEGIN PRIVATE KEY")) {
            return KeyFactory.getInstance("RSA")
                .generatePrivate(PKCS8EncodedKeySpec(der))
        }
        var pos = 0
        fun readLen(): Int {
            var len = der[pos++].toInt() and 0xFF
            if (len and 0x80 != 0) {
                val n = len and 0x7F; len = 0
                repeat(n) { len = (len shl 8) or (der[pos++].toInt() and 0xFF) }
            }
            return len
        }
        fun readInt(): BigInteger {
            check(der[pos++].toInt() == 0x02) { "invalid key" }
            val len = readLen()
            val bytes = der.copyOfRange(pos, pos + len); pos += len
            return BigInteger(bytes)
        }
        check(der[pos++].toInt() == 0x30) { "invalid key" }
        readLen()
        val version = readInt()
        check(version == BigInteger.ZERO) { "unsupported multi-prime RSA key" }
        val modulus = readInt()
        val publicExponent = readInt()
        val privateExponent = readInt()
        val primeP = readInt()
        val primeQ = readInt()
        val primeExponentP = readInt()
        val primeExponentQ = readInt()
        val crtCoefficient = readInt()
        return KeyFactory.getInstance("RSA").generatePrivate(
            RSAPrivateCrtKeySpec(
                modulus, publicExponent, privateExponent,
                primeP, primeQ, primeExponentP, primeExponentQ, crtCoefficient))
    }

    /**
     * Make sure the MQTT supervisor loop is running. The supervisor is
     * the ONLY place that creates MQTT clients and reconnects: Paho's
     * automaticReconnect is disabled, because combining it with our own
     * retries created two clients with the same clientId that kept
     * kicking each other off the broker (header stuck at 接続中…,
     * watchdog never firing because every connectionLost refreshed
     * its timestamp). Retries are uncapped with backoff capped at 30s,
     * so the connection self-heals without the 状態更新 button.
     */
    fun ensureConnected(context: Context) {
        appContext = context.applicationContext
        if (account == null) return
        if (connected && mqtt?.isConnected == true) return
        if (supervisorRunning.compareAndSet(false, true)) {
            val t = Thread { supervisorLoop() }
            t.isDaemon = true; t.name = "lepro-mqtt-supervisor"
            supervisorThread = t; t.start()
        } else {
            supervisorThread?.interrupt() // wake it to retry now
        }
    }

    /**
     * Truthful status check, called periodically while the UI is in
     * the foreground and on resume: if our flag says connected but the
     * socket is dead, say so and let the supervisor reconnect.
     */
    fun healthCheck(context: Context) {
        appContext = context.applicationContext
        if (account == null) return
        if (connected && mqtt?.isConnected != true) {
            connected = false
            logStatus("ヘルスチェック: 接続フラグと実ソケットが不一致、再接続")
            notifyChange()
        }
        if (!connected) ensureConnected(context)
    }

    private fun supervisorLoop() {
        var backoffMs = 2_000L
        try {
            while (account != null) {
                if (connected && mqtt?.isConnected == true) {
                    backoffMs = 2_000L
                    sleepQuiet(5_000)
                    continue
                }
                if (connected) { // flag/socket mismatch
                    connected = false
                    logStatus("接続が切れていたため再接続")
                    notifyChange()
                }
                val ctx = appContext
                if (ctx == null) { sleepQuiet(1_000); continue }
                if (authExpired) {
                    if (!tryRelogin(ctx)) {
                        connecting = true
                        sleepQuiet(minOf(reloginBackoffMs, 30_000L))
                        continue
                    }
                    // login() refreshed mqttInfo/account; fall through
                    // to a connect attempt in this same loop.
                }
                val info = mqttInfo
                if (info == null) {
                    // Logged in but no MQTT info (should not happen):
                    // treat as expired session and re-login.
                    authExpired = true
                    continue
                }
                connecting = true; notifyChange()
                val gen = ++sessionGen
                try {
                    connectOnce(ctx, info, gen)
                    if (gen != sessionGen || account == null) {
                        // Logged out / superseded mid-connect.
                        disconnectQuietly(mqtt)
                        continue
                    }
                    connected = true; connecting = false; error = null
                    backoffMs = 2_000L
                    logStatus("MQTT接続済み")
                    notifyChange()
                } catch (e: Exception) {
                    if (gen != sessionGen || account == null) continue
                    connected = false
                    val reason = e.message ?: e.javaClass.simpleName
                    if (isAuthFailure(reason)) {
                        authExpired = true
                        error = "セッションが切れたため再ログインします: $reason"
                        logStatus("MQTT認証失敗、再ログインへ: $reason")
                    } else {
                        error = "MQTT接続に失敗しました（自動で再試行中）: $reason"
                        logStatus("MQTT接続失敗、${backoffMs / 1000}秒後に再試行: $reason")
                    }
                    notifyChange()
                    sleepQuiet(backoffMs)
                    backoffMs = minOf(30_000L, backoffMs * 2)
                }
            }
        } finally {
            connecting = false
            supervisorRunning.set(false)
            supervisorThread = null
            // Race guard: a login may have happened while we exited.
            val ctx = appContext
            if (account != null && !connected && ctx != null)
                ensureConnected(ctx)
        }
    }

    private fun sleepQuiet(ms: Long) {
        try { Thread.sleep(ms) } catch (e: InterruptedException) { }
    }

    private fun isAuthFailure(reason: String): Boolean =
        reason.contains("auth", true) ||
            reason.contains("not authorized", true) ||
            reason.contains("401") || reason.contains("認証")

    /**
     * Re-login with stored credentials after session expiry/takeover.
     * Cooldown grows (60s -> 5min -> 15min cap) so we never ping-pong
     * rapidly with the official app, and the 20s login guard in
     * login() still applies (rate limit code -905).
     */
    private fun tryRelogin(ctx: Context): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastReloginAttempt < reloginBackoffMs) return false
        val cred = Store.loadCredentials(ctx)
        if (cred == null) {
            error = "セッションが切れています。ログアウトして再ログインしてください"
            connecting = false; notifyChange()
            sleepQuiet(30_000)
            return false
        }
        lastReloginAttempt = now
        reloginBackoffMs = minOf(15 * 60_000L, reloginBackoffMs * 5)
        logStatus("保存済み認証情報で再ログイン中…")
        connecting = true; notifyChange()
        return try {
            login(ctx, cred.first, cred.second, cred.third)
            reloginBackoffMs = 60_000L
            true
        } catch (e: Exception) {
            error = "再ログインに失敗しました（自動で再試行中）: ${e.message}"
            logStatus("再ログイン失敗: ${e.message}")
            notifyChange()
            false
        }
    }

    private fun disconnectQuietly(client: MqttClient?) {
        if (client == null) return
        try { client.disconnect(2000) } catch (e: Exception) { }
        try { client.close() } catch (e: Exception) { }
    }

    /**
     * One synchronous connect attempt on the supervisor thread:
     * disconnect any previous client first (same clientId must never
     * exist twice), connect, subscribe, query state. Throws on
     * failure; the supervisor handles backoff/retry.
     */
    private fun connectOnce(context: Context, info: JSONObject, gen: Int) {
        val old = mqtt; mqtt = null
        disconnectQuietly(old)
        val rootPem = fetchPem(info.getString("root"))
        val certPem = fetchPem(info.getString("cert"))
        val keyPem = context.assets.open("mqtt_client_key.pem")
            .bufferedReader().readText()
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null); setCertificateEntry("root", parseCert(rootPem)) }
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("client", parseRsaKey(keyPem), CharArray(0),
                arrayOf(parseCert(certPem))) }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(trustStore) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keyStore, CharArray(0)) }
        val ssl = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, tmf.trustManagers, null) }
        val client = MqttClient(
            "ssl://${info.getString("host")}:${info.getInt("port")}",
            "lepro-app-$secret", org.eclipse.paho.client.mqttv3.persist.MemoryPersistence())
        client.setCallback(object : MqttCallbackExtended {
            override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                // Flags/subscribe are handled by the supervisor after
                // connect() returns; subscribing here would deadlock
                // (SUBACK is processed by this callback thread).
                if (gen == sessionGen) logStatus("MQTT connectComplete")
            }
            override fun connectionLost(cause: Throwable?) {
                if (gen != sessionGen) return // stale client: ignore
                connected = false
                val reason = cause?.message ?: cause?.javaClass?.simpleName ?: "不明"
                if (isAuthFailure(reason)) authExpired = true
                error = "MQTTが切断されました。再接続を試みています: $reason"
                logStatus("MQTT切断: $reason")
                notifyChange()
                supervisorThread?.interrupt() // reconnect promptly
            }
            override fun messageArrived(topic: String, message: MqttMessage) {
                if (gen == sessionGen) onMessage(topic, String(message.payload))
            }
            override fun deliveryComplete(token: IMqttDeliveryToken?) { }
        })
        val opts = MqttConnectOptions().apply {
            isCleanSession = true
            keepAliveInterval = 20
            connectionTimeout = 10
            // Supervisor owns reconnects; Paho auto-reconnect plus our
            // retries created duelling clients with the same clientId.
            isAutomaticReconnect = false
            socketFactory = ssl.socketFactory
        }
        mqtt = client
        logStatus("MQTT接続試行中…")
        client.connect(opts) // blocks supervisor thread, max ~10s
        var subError: String? = null
        devices.forEach { d ->
            Protocol.subscriptionTopics(d.did).forEach {
                try { client.subscribe(it, 0) }
                catch (e: Exception) { subError = e.message } }
            publishNow(client, Protocol.topicGet(d.did), Protocol.getPayload())
        }
        secret?.let {
            try { client.subscribe("le/$it/act/app/exe", 0) }
            catch (e: Exception) { subError = e.message } }
        if (subError != null) throw LeproException("状態の購読に失敗しました: $subError")
    }

    private fun publishNow(client: MqttClient, topic: String, payload: String) {
        try {
            client.publish(topic, MqttMessage(payload.toByteArray()).apply { qos = 0 })
        } catch (e: Exception) { }
    }

    private fun onMessage(topic: String, payloadText: String) {
        val payload = try { JSONObject(payloadText) } catch (e: Exception) { return }
        if (topic == "le/$secret/act/app/exe") {
            val action = payload.optJSONObject("d")?.optString("action")
            if (!action.isNullOrEmpty()) {
                // Session taken over elsewhere: supervisor re-logs in
                // with stored credentials (with growing cooldown).
                authExpired = true
                connected = false
                error = "別端末でログインされたため、再ログインします…"
                logStatus("別端末ログインを検知、再ログインへ")
                notifyChange()
                val c = mqtt; mqtt = null
                mqttExecutor.execute { disconnectQuietly(c) }
                supervisorThread?.interrupt()
            }
            return
        }
        val parts = topic.split("/")
        if (parts.size < 4 || parts[0] != "le" || parts[2] != "prp") return
        val d = payload.optJSONObject("d") ?: return
        synchronized(state) {
            val cur = state[parts[1]] ?: return
            d.keys().forEach { cur.put(it, d.get(it)) }
        }
        notifyChange()
    }

    fun queryState(did: String) {
        val client = mqtt ?: return
        // Async: publish can block on a stalled socket (ANR from UI thread).
        mqttExecutor.execute {
            publishNow(client, Protocol.topicGet(did), Protocol.getPayload()) }
    }

    /**
     * Animation frame publish: synchronous QoS0 on the caller's thread
     * (AnimService worker), bypassing mqttExecutor so frames are never
     * queued behind other work or dropped unevenly. Latest-frame-wins
     * is inherent: the service computes color from elapsed time.
     */
    fun commandFrame(did: String, values: Map<String, Any>) {
        val client = mqtt
        if (client == null || !connected)
            throw LeproException("MQTT未接続です")
        client.publish(Protocol.topicSet(did),
            MqttMessage(Protocol.setPayload(values).toByteArray())
                .apply { qos = 0 })
    }

    fun command(did: String, values: Map<String, Any>, quiet: Boolean = false) {
        val client = mqtt
        if (client == null || !connected)
            throw LeproException("MQTT未接続です。少し待ってから再試行してください")
        val payload = Protocol.setPayload(values)
        val queuedAt = System.currentTimeMillis()
        mqttExecutor.execute {
            // Drop stale animation frames instead of replaying them late.
            if (System.currentTimeMillis() - queuedAt > 500) return@execute
            try {
                client.publish(Protocol.topicSet(did),
                    MqttMessage(payload.toByteArray()).apply { qos = 0 })
            } catch (e: Exception) {
                error = "送信に失敗しました: ${e.message}"; notifyChange()
            }
        }
        if (!quiet) {
            synchronized(state) {
                val cur = state.getOrPut(did) { JSONObject() }
                values.forEach { (k, v) -> cur.put(k, v) }
            }
            notifyChange()
        }
    }
}
