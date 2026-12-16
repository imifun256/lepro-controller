package dev.imifun.leprocontroller

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val bg = 0xFF0B1220.toInt()
    private val card = 0xFF16213A.toInt()
    private val accent = 0xFF5AC8FA.toInt()
    private val muted = 0xFF9FB3C8.toInt()
    private lateinit var root: LinearLayout
    private var selectedDid: String? = null
    private var editorSteps = mutableListOf(
        AnimStep(0x7FD4FF, 90.0, 3.0, true), AnimStep(0xFFFFFF, 50.0, 3.0, true))
    private var editorLoop = true
    private var editorSpeed = 1.0
    private var brightnessPct = 100.0
    private var kelvin = 4000.0
    private var updatingUi = false
    private val lastRebuild = java.util.concurrent.atomic.AtomicLong(0)
    private var cachedAnimations: MutableList<Animation>? = null
    // Full-screen loading overlay shown while authenticating or while
    // MQTT is not connected, so stale controls are never operable.
    private lateinit var overlay: LinearLayout
    private lateinit var overlaySpinner: ProgressBar
    private lateinit var overlayStatus: TextView
    private lateinit var overlayError: TextView
    private lateinit var overlayRetry: Button
    private var authenticating = false
    private var authStatus = "ログイン中…"
    private var authGen = 0
    private var overlaySignature = ""
    private var lastStatusSig = ""
    private var wifiScreen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT >= 33)
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(bg)
            clipChildren = false; clipToPadding = false
            setPadding(dp(16), dp(16), dp(16), dp(32)) }
        val frame = FrameLayout(this).apply { setBackgroundColor(bg) }
        frame.addView(ScrollView(this).apply { setBackgroundColor(bg); addView(root) })
        overlay = buildOverlay()
        frame.addView(overlay)
        setContentView(frame)
        LeproClient.onChange = {
            // Overlay must react promptly to connect/disconnect, unlike
            // the throttled full rebuild below. updateOverlay() is cheap
            // and no-ops when the displayed state is unchanged.
            runOnUiThread { updateOverlay() }
            // Connection-status changes rebuild immediately so the
            // header never lags behind the overlay (接続中… stuck).
            val sig = "${LeproClient.connected}|${LeproClient.connecting}|" +
                "${LeproClient.error ?: ""}"
            if (sig != lastStatusSig) {
                lastStatusSig = sig
                runOnUiThread { if (LeproClient.account != null &&
                    currentFocus !is EditText && !wifiScreen) showMain() }
            }
            // Throttle rebuilds: MQTT state reports can arrive several
            // times per second during animations. Called from MQTT and
            // worker threads, so the throttle must be atomic.
            val now = System.currentTimeMillis()
            val prev = lastRebuild.get()
            if (now - prev > 2000 && lastRebuild.compareAndSet(prev, now)) {
                runOnUiThread { if (LeproClient.account != null &&
                    currentFocus !is EditText) showMain() }
            }
        }
        if (LeproClient.account != null) {
            // Process may have survived with MQTT dead: restart it.
            LeproClient.ensureConnected(this)
            showMain(); return
        }
        // KeyStore decryption + login are IO: keep them off the UI thread.
        authenticating = true; authStatus = "自動ログイン中…"
        val gen = authGen
        showMessage("自動ログイン中…"); updateOverlay()
        thread {
            val cred = Store.loadCredentials(this)
            if (cred == null) { runOnUiThread {
                if (gen == authGen) { authenticating = false; showLogin(null) } }
                return@thread }
            try { LeproClient.login(this, cred.first, cred.second, cred.third)
                if (gen != authGen) { LeproClient.logout(); return@thread }
                runOnUiThread { authenticating = false; showMain() }
            } catch (e: Exception) { runOnUiThread {
                if (gen == authGen) { authenticating = false; showLogin(e.message) } } }
        }
    }

    private val healthHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val healthTick = object : Runnable {
        override fun run() {
            // Periodic truthful health check while in foreground:
            // catches dead sockets / stuck 接続中… without user action.
            LeproClient.healthCheck(this@MainActivity)
            updateOverlay()
            healthHandler.postDelayed(this, 10_000)
        }
    }

    override fun onResume() {
        super.onResume()
        LeproClient.healthCheck(this)
        if (::overlay.isInitialized) updateOverlay()
        healthHandler.removeCallbacks(healthTick)
        healthHandler.postDelayed(healthTick, 10_000)
    }

    override fun onPause() {
        healthHandler.removeCallbacks(healthTick)
        super.onPause()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun text(s: String, size: Float = 15f, color: Int = Color.WHITE,
                     bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        includeFontPadding = true
        // Multiplier (not extra-only) spacing: extra is added only
        // between lines, so the last line's descenders got no room
        // and were clipped (header MQTT status). 1.25x scales every
        // line box including the last; bottom padding is belt+braces
        // for OEM Japanese fonts with tight descent metrics.
        setLineSpacing(0f, 1.25f)
        setPadding(0, dp(4), 0, dp(8)) }
    private fun button(s: String, primary: Boolean = false, onClick: () -> Unit) =
        Button(this).apply {
            text = s; isAllCaps = false
            includeFontPadding = true
            gravity = Gravity.CENTER
            minHeight = dp(52); minimumHeight = dp(52)
            setPadding(dp(16), dp(12), dp(16), dp(14))
            setTextColor(if (primary) 0xFF06283D.toInt() else Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(if (primary) accent else 0xFF22345A.toInt()) }
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(6); bottomMargin = dp(6) } }
    private fun cardView(): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat(); setColor(card) }
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8); bottomMargin = dp(8) } }
        root.addView(c); return c
    }
    private fun input(hint: String, password: Boolean = false) = EditText(this).apply {
        this.hint = hint; setTextColor(Color.WHITE); setHintTextColor(muted)
        if (password) inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_PASSWORD
        background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat(); setColor(0xFF0E1930.toInt()) }
        includeFontPadding = true
        setPadding(dp(12), dp(12), dp(12), dp(14))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(6); bottomMargin = dp(6) } }
    private fun header() {
        root.removeAllViews()
        root.addView(text("💡 Lepro Controller", 22f, Color.WHITE, true))
        root.addView(text("公式アプリの代わりに使う自作クライアント", 13f, muted))
    }
    private fun showMessage(msg: String) { header(); root.addView(text(msg, 15f, muted)) }

    // ------------------------------------------------------------ loading overlay
    private fun buildOverlay(): LinearLayout {
        val o = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(bg)
            setPadding(dp(32), dp(32), dp(32), dp(32))
            // Swallow touches so controls underneath stay inoperable.
            isClickable = true; isFocusable = true
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT) }
        o.addView(text("💡 Lepro Controller", 24f, Color.WHITE, true)
            .apply { gravity = Gravity.CENTER })
        overlaySpinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList =
                android.content.res.ColorStateList.valueOf(accent)
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
                .apply { topMargin = dp(32); bottomMargin = dp(16) } }
        o.addView(overlaySpinner)
        overlayStatus = text("接続中…", 16f, muted).apply { gravity = Gravity.CENTER }
        o.addView(overlayStatus)
        overlayError = text("", 14f, 0xFFFF8A8A.toInt()).apply {
            gravity = Gravity.CENTER; visibility = View.GONE }
        o.addView(overlayError)
        overlayRetry = button("再接続", primary = true) {
            LeproClient.ensureConnected(this)
            overlaySignature = ""; updateOverlay() }
        overlayRetry.visibility = View.GONE
        o.addView(overlayRetry)
        // Logout stays reachable so the user is never trapped here
        // (e.g. session taken over by the official app / web client).
        o.addView(button("ログアウト") { doLogout() })
        return o
    }

    /**
     * Show the loading overlay while authenticating or while MQTT is
     * not connected. Connecting/reconnecting shows a spinner; a failed
     * or watchdog-timed-out attempt (connecting=false with an error)
     * swaps the spinner for the reason plus a retry button instead of
     * spinning forever. UI thread only; no network work here.
     */
    private fun updateOverlay() {
        if (!::overlay.isInitialized) return
        val show = !wifiScreen && (authenticating ||
            (LeproClient.account != null && !LeproClient.connected))
        if (!show) {
            overlaySignature = ""
            // Instant hide, no fade-out: the old fade raced with a
            // quick disconnect (show during fade-out left the overlay
            // GONE while header said 接続中… and controls were exposed).
            overlay.animate().cancel()
            overlay.visibility = View.GONE; overlay.alpha = 1f
            return
        }
        val connecting = authenticating || LeproClient.connecting
        val err = if (authenticating) null else LeproClient.error
        val status = when {
            authenticating -> authStatus
            LeproClient.connecting -> "接続中…"
            else -> "未接続" }
        val sig = "$status|${err ?: ""}|$connecting"
        if (sig == overlaySignature && overlay.visibility == View.VISIBLE &&
            overlay.alpha == 1f) return
        overlaySignature = sig
        overlayStatus.text = status
        overlaySpinner.visibility = if (connecting) View.VISIBLE else View.GONE
        overlayError.text = if (err.isNullOrEmpty()) "" else "⚠ $err"
        overlayError.visibility = if (err.isNullOrEmpty()) View.GONE else View.VISIBLE
        overlayRetry.visibility = if (connecting) View.GONE else View.VISIBLE
        // Always force fully visible when showing (no fade state can
        // leave it transparent/gone while disconnected).
        overlay.animate().cancel()
        overlay.alpha = 1f; overlay.visibility = View.VISIBLE
        overlay.bringToFront()
    }

    private fun doLogout() {
        authGen++; authenticating = false
        AnimService.stop(this)
        LeproClient.logout(); Store.clearCredentials(this)
        selectedDid = null; showLogin(null)
    }

    // ------------------------------------------------------------ login
    private fun showLogin(error: String?) {
        header(); updateOverlay()
        if (error != null) root.addView(text("⚠ $error", 14f, 0xFFFF8A8A.toInt()))
        val c = cardView()
        c.addView(text("ログイン", 18f, Color.WHITE, true))
        c.addView(text("⚠ Leproは1アカウントにつき有効なセッションが1つだけです。" +
            "ここでログインすると公式アプリやWeb版がログアウトされる場合があります。" +
            "おすすめ：別のメールアドレスで2つ目のLeproアカウントを作り、" +
            "公式アプリでデバイスをそのアカウントに共有して、ここでは2つ目のアカウントでログインしてください。",
            13f, 0xFFFFD479.toInt()))
        val email = input("メールアドレス")
        val password = input("パスワード", password = true)
        c.addView(text("メールアドレス", 13f, muted)); c.addView(email)
        c.addView(text("パスワード", 13f, muted)); c.addView(password)
        c.addView(text("リージョン", 13f, muted))
        val regionSpinner = Spinner(this)
        val regionLabels = listOf("自動判定", "Far East（日本・アジア）", "Europe", "North America")
        val regionValues = listOf<String?>(null, "far_east", "europe", "north_america")
        regionSpinner.adapter = ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item, regionLabels)
        c.addView(regionSpinner)
        val status = text("", 14f, muted); c.addView(status)
        c.addView(button("ログイン", primary = true) {
            val account = email.text.toString().trim()
            val pass = password.text.toString()
            if (account.isEmpty() || pass.isEmpty()) {
                status.text = "メールアドレスとパスワードを入力してください"; return@button }
            status.text = "ログイン中…"
            val region = regionValues[regionSpinner.selectedItemPosition]
            authenticating = true; authStatus = "ログイン中…"
            val gen = authGen; updateOverlay()
            thread {
                try {
                    LeproClient.login(this, account, pass, region)
                    if (gen != authGen) { LeproClient.logout(); return@thread }
                    Store.saveCredentials(this, account, pass, region)
                    runOnUiThread { authenticating = false; showMain() }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (gen == authGen) {
                            authenticating = false; updateOverlay()
                            status.text = "⚠ ${e.message}" } }
                }
            }
        })
        c.addView(text("認証情報はこの端末内（AndroidKeyStoreで暗号化）にのみ保存されます。",
            12f, muted))
    }

    // ------------------------------------------------------------ main
    private fun showMain() {
        wifiScreen = false
        if (selectedDid == null) selectedDid = LeproClient.devices.firstOrNull()?.did
        header()
        val statusLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false; gravity = Gravity.CENTER_VERTICAL
            clipChildren = false; clipToPadding = false }
        statusLine.addView(text(
            "${LeproClient.account ?: ""} / MQTT: " + when {
                LeproClient.connected -> "接続済み"
                LeproClient.connecting -> "接続中…"
                else -> "未接続" }, 13f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        statusLine.addView(Button(this).apply {
            text = "状態更新"; isAllCaps = false; setTextColor(Color.WHITE)
            includeFontPadding = true; gravity = Gravity.CENTER
            minHeight = dp(48); minimumHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(12))
            setBackgroundColor(0xFF22345A.toInt())
            setOnClickListener {
                if (LeproClient.connected)
                    selectedDid?.let { LeproClient.queryState(it) }
                else LeproClient.ensureConnected(this@MainActivity)
            } })
        statusLine.addView(Button(this).apply {
            text = "ログアウト"; isAllCaps = false; setTextColor(0xFFFF8A8A.toInt())
            includeFontPadding = true; gravity = Gravity.CENTER
            minHeight = dp(48); minimumHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(12))
            setBackgroundColor(0xFF22345A.toInt())
            setOnClickListener { doLogout() } })
        root.addView(statusLine)
        LeproClient.lastTransition?.let {
            root.addView(text(it, 11f, muted)) }
        LeproClient.error?.let { root.addView(text("⚠ $it", 14f, 0xFFFF8A8A.toInt())) }
        AnimService.currentName?.let {
            root.addView(text("▶ アニメーション実行中: $it", 14f, accent)) }

        if (LeproClient.devices.size > 1) {
            val spinner = Spinner(this)
            spinner.adapter = ArrayAdapter(this,
                android.R.layout.simple_spinner_dropdown_item,
                LeproClient.devices.map { "${it.name} (${it.series})" })
            spinner.setSelection(LeproClient.devices.indexOfFirst { it.did == selectedDid })
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    val did = LeproClient.devices[pos].did
                    if (did != selectedDid) { selectedDid = did; showMain() } }
                override fun onNothingSelected(p: AdapterView<*>?) { }
            }
            root.addView(spinner)
        }
        root.addView(button("📶 Wi-Fi設定（電球のペアリング）") { showWifiSetup() })
        val device = LeproClient.devices.firstOrNull { it.did == selectedDid }
        if (device == null) {
            root.addView(text("デバイスがありません", 15f, muted))
            updateOverlay(); return }
        val did = device.did
        val st = synchronized(LeproClient.state) { LeproClient.state[did] }
        val isOn = if (st?.has("d1") == true) st.optInt("d1") > 0 else null
        if (st?.has("d3") == true) brightnessPct = st.optInt("d3") / 10.0
        if (st?.has("d4") == true) kelvin = Protocol.tempToKelvin(st.optInt("d4")).toDouble()
        val currentColor = Protocol.leproHsvToColor(st?.optString("d5")) ?: 0x7FD4FF

        val c = cardView()
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false; gravity = Gravity.CENTER_VERTICAL
            clipChildren = false; clipToPadding = false }
        titleRow.addView(text("${device.name}  ${device.series}", 18f, Color.WHITE, true).apply {
            layoutParams = LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showRenameDialog(device) } })
        titleRow.addView(Button(this).apply {
            text = "✏ 名前変更"; isAllCaps = false; setTextColor(accent)
            includeFontPadding = true; gravity = Gravity.CENTER
            minHeight = dp(48); minimumHeight = dp(48)
            setPadding(dp(10), dp(10), dp(10), dp(12))
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { showRenameDialog(device) } })
        titleRow.addView(Switch(this).apply {
            updatingUi = true; isChecked = isOn == true; updatingUi = false
            setOnCheckedChangeListener { _, checked ->
                if (!updatingUi) command(did, Protocol.onPayload(checked)) } })
        c.addView(titleRow)
        c.addView(text(when (isOn) { true -> "オン"; false -> "オフ"; null -> "状態不明" },
            13f, muted))
        c.addView(text("明るさ ${brightnessPct.toInt()}%", 14f))
        c.addView(SeekBar(this).apply {
            max = 99; progress = (brightnessPct - 1).toInt().coerceIn(0, 99)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) brightnessPct = p + 1.0 }
                override fun onStartTrackingTouch(sb: SeekBar?) { }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    command(did, Protocol.whitePayload(
                        Protocol.pctToBrightness(brightnessPct), kelvin)) }
            }) })
        c.addView(text("色", 14f))
        val swatches = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false }
        listOf(0xFFFFFF, 0xFFD9A0, 0xFF8C42, 0xFF4040, 0xFF6FB5, 0xC44DFF,
            0x5A5AFF, 0x3DC8FF, 0x4DFF6A).forEach { col ->
            swatches.addView(View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(col or 0xFF000000.toInt()) }
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
                    .apply { marginEnd = dp(8) }
                setOnClickListener {
                    command(did, Protocol.colorPayload(col or 0xFF000000.toInt(), brightnessPct)) }
            }) }
        c.addView(swatches)
        // HSV picker: hue + saturation sliders with preview
        val hsv = FloatArray(3); Color.colorToHSV(currentColor, hsv)
        var hue = hsv[0]; var sat = hsv[1]
        val preview = View(this).apply {
            setBackgroundColor(currentColor)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40))
                .apply { topMargin = dp(8); bottomMargin = dp(8) } }
        c.addView(preview)
        fun hsvSlider(label: String, maxV: Int, initial: Int, onChange: (Int) -> Unit) {
            c.addView(text(label, 13f, muted))
            c.addView(SeekBar(this).apply {
                max = maxV; progress = initial
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                        if (fromUser) { onChange(p)
                            preview.setBackgroundColor(Color.HSVToColor(
                                floatArrayOf(hue, sat, 1f))) } }
                    override fun onStartTrackingTouch(sb: SeekBar?) { }
                    override fun onStopTrackingTouch(sb: SeekBar?) {
                        command(did, Protocol.colorPayload(
                            Color.HSVToColor(floatArrayOf(hue, sat, 1f)), brightnessPct)) }
                }) })
        }
        hsvSlider("色相", 360, hue.toInt()) { hue = it.toFloat() }
        hsvSlider("彩度", 100, (sat * 100).toInt()) { sat = it / 100f }
        c.addView(text("白色（色温度）${kelvin.toInt()}K", 14f))
        c.addView(SeekBar(this).apply {
            max = Protocol.MAX_KELVIN - Protocol.MIN_KELVIN
            progress = (kelvin - Protocol.MIN_KELVIN).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) kelvin = Protocol.MIN_KELVIN + p.toDouble() }
                override fun onStartTrackingTouch(sb: SeekBar?) { }
                override fun onStopTrackingTouch(sb: SeekBar?) { }
            }) })
        c.addView(button("白色にする") {
            command(did, Protocol.whitePayload(
                Protocol.pctToBrightness(brightnessPct), kelvin)) })

        showAnimation(did)
        updateOverlay()
    }

    private fun showRenameDialog(device: Device) {
        val nameInput = input("ライトの名前").apply {
            setText(device.name); setSelection(device.name.length) }
        AlertDialog.Builder(this)
            .setTitle("ライトの名前を変更")
            .setView(nameInput)
            .setPositiveButton("保存") { _, _ ->
                val newName = nameInput.text.toString().trim()
                if (newName.isEmpty()) {
                    Toast.makeText(this, "名前を入力してください",
                        Toast.LENGTH_SHORT).show(); return@setPositiveButton }
                if (newName.length > 30) {
                    Toast.makeText(this, "名前は30文字以内にしてください",
                        Toast.LENGTH_SHORT).show(); return@setPositiveButton }
                thread {
                    try {
                        LeproClient.renameDevice(device, newName)
                        runOnUiThread {
                            Toast.makeText(this, "名前を変更しました: $newName",
                                Toast.LENGTH_SHORT).show(); showMain() }
                    } catch (e: Exception) { runOnUiThread {
                        Toast.makeText(this, "名前変更に失敗: ${e.message}",
                            Toast.LENGTH_LONG).show() } }
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun command(did: String, values: Map<String, Any>) {
        AnimService.stop(this)
        thread {
            try { LeproClient.command(did, values) }
            catch (e: Exception) { runOnUiThread {
                Toast.makeText(this, e.message, Toast.LENGTH_LONG).show() } }
        }
    }

    // ------------------------------------------------------------ animation
    private fun showAnimation(did: String) {
        val c = cardView()
        c.addView(text("🎬 アニメーション", 18f, Color.WHITE, true))
        c.addView(text("プリセット", 13f, muted))
        val presetRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false }
        val presetRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false }
        Presets.all().forEachIndexed { i, preset ->
            val b = Button(this).apply {
                text = preset.name; isAllCaps = false; setTextColor(Color.WHITE)
                includeFontPadding = true; gravity = Gravity.CENTER
                minHeight = dp(52); minimumHeight = dp(52)
                setPadding(dp(10), dp(12), dp(10), dp(14))
                setBackgroundColor(0xFF22345A.toInt())
                layoutParams = LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(6); topMargin = dp(4); bottomMargin = dp(4) }
                setOnClickListener { startAnim(did, preset) } }
            (if (i < 2) presetRow1 else presetRow2).addView(b)
        }
        c.addView(presetRow1); c.addView(presetRow2)
        if (AnimService.currentName != null)
            c.addView(button("アニメーション停止") { AnimService.stop(this); showMain() })

        c.addView(text("✏ エディタ", 16f, Color.WHITE, true))
        val nameInput = input("名前").apply { setText("マイ・アニメーション") }
        c.addView(text("名前", 13f, muted)); c.addView(nameInput)
        c.addView(text("ステップ（色 → 次の色へ）", 13f, muted))
        val stepsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c.addView(stepsBox)
        fun renderSteps() {
            stepsBox.removeAllViews()
            editorSteps.forEachIndexed { index, step ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    isBaselineAligned = false; clipChildren = false; clipToPadding = false }
                row.addView(View(this).apply {
                    setBackgroundColor(step.color or 0xFF000000.toInt())
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                        .apply { marginEnd = dp(8) }
                    setOnClickListener { cycleColor(step); renderSteps() } })
                val dur = EditText(this).apply {
                    setText(step.duration.toString()); setTextColor(Color.WHITE)
                    includeFontPadding = true
                    setPadding(dp(6), dp(8), dp(6), dp(10))
                    inputType = InputType.TYPE_CLASS_NUMBER or
                        InputType.TYPE_NUMBER_FLAG_DECIMAL
                    layoutParams = LinearLayout.LayoutParams(dp(70),
                        ViewGroup.LayoutParams.WRAP_CONTENT) }
                row.addView(dur); row.addView(text("秒", 13f, muted))
                val bright = EditText(this).apply {
                    setText(step.brightness.toInt().toString()); setTextColor(Color.WHITE)
                    includeFontPadding = true
                    setPadding(dp(6), dp(8), dp(6), dp(10))
                    inputType = InputType.TYPE_CLASS_NUMBER
                    layoutParams = LinearLayout.LayoutParams(dp(60),
                        ViewGroup.LayoutParams.WRAP_CONTENT) }
                row.addView(bright); row.addView(text("%", 13f, muted))
                val fadeSwitch = Switch(this).apply {
                    text = "フェード"; setTextColor(Color.WHITE); isChecked = step.fade
                    includeFontPadding = true
                    setPadding(dp(4), dp(8), dp(4), dp(10))
                    setOnCheckedChangeListener { _, v -> step.fade = v } }
                row.addView(fadeSwitch)
                row.addView(Button(this).apply {
                    text = "✕"; setTextColor(0xFFFF8A8A.toInt())
                    includeFontPadding = true; gravity = Gravity.CENTER
                    minHeight = dp(48); minimumHeight = dp(48)
                    setPadding(dp(12), dp(10), dp(12), dp(12))
                    setBackgroundColor(Color.TRANSPARENT)
                    setOnClickListener {
                        syncSteps(stepsBox)
                        if (editorSteps.size > 1) editorSteps.removeAt(index)
                        renderSteps() } })
                row.tag = Pair(dur, bright)
                stepsBox.addView(row)
            }
        }
        renderSteps()
        c.addView(button("＋ ステップ追加") {
            syncSteps(stepsBox)
            editorSteps.add(AnimStep(0x7FD4FF, 80.0, 2.0, true)); renderSteps() })
        val loopSwitch = Switch(this).apply {
            text = "ループ"; setTextColor(Color.WHITE); isChecked = editorLoop
            includeFontPadding = true
            setPadding(dp(4), dp(8), dp(4), dp(10))
            setOnCheckedChangeListener { _, v -> editorLoop = v } }
        c.addView(loopSwitch)
        c.addView(text("速度", 13f, muted))
        c.addView(SeekBar(this).apply {
            max = 39; progress = ((editorSpeed - 0.1) * 10).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) editorSpeed = 0.1 + p / 10.0 }
                override fun onStartTrackingTouch(sb: SeekBar?) { }
                override fun onStopTrackingTouch(sb: SeekBar?) { }
            }) })
        fun editorAnimation(): Animation {
            syncSteps(stepsBox)
            return Animation(nameInput.text.toString().ifEmpty { "アニメーション" },
                editorLoop, editorSpeed, 5.0,
                editorSteps.map { it.copy() }.toMutableList())
        }
        c.addView(button("▶ 再生", primary = true) { startAnim(did, editorAnimation()) })
        c.addView(button("保存") {
            val anim = editorAnimation()
            val saved = animations().filter { it.name != anim.name }.toMutableList()
            saved.add(anim); cachedAnimations = saved
            Store.saveAnimations(this, saved)
            Toast.makeText(this, "保存しました", Toast.LENGTH_SHORT).show(); showMain() })
        val saved = animations()
        if (saved.isNotEmpty()) {
            c.addView(text("保存済み", 13f, muted))
            saved.forEach { anim ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL
                    isBaselineAligned = false; gravity = Gravity.CENTER_VERTICAL }
                row.addView(Button(this).apply {
                    text = "▶ ${anim.name}"; isAllCaps = false; setTextColor(Color.WHITE)
                    includeFontPadding = true; gravity = Gravity.CENTER
                    minHeight = dp(52); minimumHeight = dp(52)
                    setPadding(dp(12), dp(12), dp(12), dp(14))
                    setBackgroundColor(0xFF22345A.toInt())
                    layoutParams = LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener { startAnim(did, anim) } })
                row.addView(Button(this).apply {
                    text = "削除"; setTextColor(0xFFFF8A8A.toInt())
                    includeFontPadding = true; gravity = Gravity.CENTER
                    minHeight = dp(48); minimumHeight = dp(48)
                    setPadding(dp(12), dp(10), dp(12), dp(12))
                    setBackgroundColor(Color.TRANSPARENT)
                    setOnClickListener {
                        val rest = animations().filter { it.name != anim.name }
                            .toMutableList()
                        cachedAnimations = rest
                        Store.saveAnimations(this@MainActivity, rest)
                        showMain() } })
                c.addView(row)
            }
        }
        c.addView(text("色の四角をタップすると色が切り替わります。" +
            "アニメーションは通知付きのフォアグラウンドサービスで実行され、" +
            "画面を消しても続きます（最大5回/秒の色更新）。", 12f, muted))
    }

    /** Cached so showMain() rebuilds don't re-read/parse storage each time. */
    private fun animations(): MutableList<Animation> =
        cachedAnimations ?: Store.loadAnimations(this).also { cachedAnimations = it }

    private fun syncSteps(stepsBox: LinearLayout) {
        for (i in 0 until minOf(stepsBox.childCount, editorSteps.size)) {
            val row = stepsBox.getChildAt(i)
            val pair = row.tag as? Pair<*, *> ?: continue
            val dur = (pair.first as EditText).text.toString().toDoubleOrNull()
            val bright = (pair.second as EditText).text.toString().toDoubleOrNull()
            if (dur != null) editorSteps[i].duration = dur.coerceIn(0.1, 3600.0)
            if (bright != null) editorSteps[i].brightness = bright.coerceIn(1.0, 100.0)
        }
    }

    private fun cycleColor(step: AnimStep) {
        val palette = listOf(0x7FD4FF, 0xFFFFFF, 0xFFD9A0, 0xFF8C42, 0xFF4040,
            0xFF6FB5, 0xC44DFF, 0x5A5AFF, 0x3DC8FF, 0x4DFF6A)
        val idx = palette.indexOf(step.color and 0xFFFFFF)
        step.color = palette[(idx + 1) % palette.size]
    }


    // ------------------------------------------------------------ Wi-Fi setup
    private fun showWifiSetup() {
        wifiScreen = true
        header(); updateOverlay()
        val c = cardView()
        c.addView(text("📶 Wi-Fi設定（ペアリング）", 18f, Color.WHITE, true))
        c.addView(text("電球をペアリングモードにしてからスキャンしてください。" +
            "B1のリセット：壁スイッチを約2秒間隔でOFF→ONを4回。" +
            "青く点滅したらペアリングモードです。", 13f, muted))
        c.addView(text("⚠ リセットすると現在のWi-Fi設定が消えます。" +
            "設定し直す準備ができてから行ってください。Wi-Fiは2.4GHz帯のみ対応です。",
            13f, 0xFFFFD479.toInt()))
        val status = text("", 14f, muted).apply {
            setTextIsSelectable(true) }
        val logLines = mutableListOf<String>()
        fun log(msg: String) {
            logLines.add(msg)
            status.text = logLines.joinToString("\n")
        }
        val deviceList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL }
        var selected: Provisioning.Found? = null
        val ssidInput = input("Wi-FiのSSID（2.4GHz）")
        currentSsid()?.let { ssidInput.setText(it) }
        val passInput = input("Wi-Fiパスワード", password = true)
        c.addView(button("🔍 ペアリング中の電球をスキャン", primary = true) {
            if (!ensureBlePermissions()) {
                status.text = "Bluetooth権限を許可してからもう一度押してください"
                return@button }
            deviceList.removeAllViews(); selected = null
            status.text = "スキャン中…（10秒）"
            thread {
                val err = Provisioning.scan(this, 10) { found ->
                    runOnUiThread {
                        val label = "${found.name ?: "Leproデバイス"}  ${found.mac}  " +
                            "pid=${found.pid ?: "?"} v${found.versionCode} (電波 ${found.rssi}dBm)" +
                            if (found.isBond) " ⚠既にbond済み" else ""
                        deviceList.addView(button(label) {
                            selected = found
                            status.text = "選択中: $label" })
                    }
                }
                runOnUiThread {
                    status.text = err ?: if (deviceList.childCount == 0)
                        "見つかりませんでした。電球が青く点滅しているか、" +
                        "スマホのBluetoothがONか確認してください"
                    else "電球を選んで、SSIDとパスワードを入れてください"
                }
            }
        })
        c.addView(deviceList)
        c.addView(text("SSID", 13f, muted)); c.addView(ssidInput)
        c.addView(text("パスワード", 13f, muted)); c.addView(passInput)
        c.addView(button("この電球にWi-Fiを設定する", primary = true) {
            val found = selected
            val ssid = ssidInput.text.toString().trim()
            val pass = passInput.text.toString()
            if (found == null) { status.text = "先にスキャンして電球を選んでください"; return@button }
            if (ssid.isEmpty()) { status.text = "SSIDを入力してください"; return@button }
            logLines.clear()
            log("設定開始: ${found.mac} pid=${found.pid} v${found.versionCode}")
            thread {
                val result = Provisioning.provision(this, found, ssid, pass) { msg ->
                    runOnUiThread { log(msg) } }
                runOnUiThread {
                    log(result)
                    if (result.startsWith("⚠"))
                        log("↑ この画面のスクショを送ってくれれば原因を特定できます")
                }
            }
        })
        c.addView(status)
        c.addView(button("← 戻る") { showMain() })
    }

    private fun ensureBlePermissions(): Boolean {
        val needed = mutableListOf<String>()
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            needed += android.Manifest.permission.BLUETOOTH_SCAN
            needed += android.Manifest.permission.BLUETOOTH_CONNECT
        } else {
            needed += android.Manifest.permission.ACCESS_FINE_LOCATION
        }
        val missing = needed.filter {
            checkSelfPermission(it) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return true
        requestPermissions(missing.toTypedArray(), 2)
        return false
    }

    private fun currentSsid(): String? = try {
        val wm = applicationContext.getSystemService(WIFI_SERVICE)
                as android.net.wifi.WifiManager
        @Suppress("DEPRECATION")
        wm.connectionInfo?.ssid?.trim('"')
            ?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
    } catch (e: Exception) { null }

    private fun startAnim(did: String, anim: Animation) {
        if (!LeproClient.connected) {
            Toast.makeText(this, "MQTT未接続です。少し待ってから再試行してください",
                Toast.LENGTH_LONG).show(); return }
        AnimService.start(this, did, anim)
        Toast.makeText(this, "アニメーション開始: ${anim.name}", Toast.LENGTH_SHORT).show()
        showMain()
    }
}
