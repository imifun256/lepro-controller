package dev.imifun.leprocontroller

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.IBinder
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/** Foreground service running the animation loop (max 5 updates/sec),
 *  mirroring the web client's server-side loop. */
class AnimService : Service() {
    @Volatile private var running = false
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopAnim(); return START_NOT_STICKY }
        val did = intent?.getStringExtra("did") ?: return START_NOT_STICKY
        val animJson = intent.getStringExtra("animation") ?: return START_NOT_STICKY
        val anim = Animation.fromJson(org.json.JSONObject(animJson))
        startForeground(NOTIF_ID, buildNotification(anim.name))
        stopWorker()
        running = true
        currentName = anim.name
        worker = thread(name = "lepro-anim") { runLoop(did, anim) }
        return START_NOT_STICKY
    }

    private fun stopWorker() { running = false; worker?.interrupt(); worker = null }
    private fun stopAnim() { stopWorker(); currentName = null; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
    override fun onDestroy() { stopWorker(); currentName = null; super.onDestroy() }

    private fun runLoop(did: String, anim: Animation) {
        val steps = anim.steps
        if (steps.isEmpty()) { stopAnim(); return }
        val speed = max(0.1, min(4.0, anim.speed))
        val rate = max(0.5, min(5.0, anim.rate))
        val intervalMs = (1000.0 / rate).toLong()
        val totalMs = steps.sumOf { max(0.1, it.duration) / speed } * 1000.0
        try {
            LeproClient.commandFrame(did, Protocol.onPayload(true))
            val t0 = System.nanoTime()
            var frame = 0L
            var last: Map<String, Any>? = null
            while (running) {
                // Fixed-rate timeline: color is a pure function of elapsed
                // time, and we sleep until the next frame deadline, so
                // publish latency does not accumulate as drift/jitter.
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
                if (!anim.loop && elapsedMs >= totalMs) break
                val posMs = if (anim.loop) elapsedMs % totalMs else elapsedMs
                val values = colorAt(steps, speed, posMs)
                if (values != last) {
                    // Direct QoS0 publish on this thread: routing frames
                    // through the shared MQTT executor queue added
                    // variable delay and dropped frames unevenly.
                    LeproClient.commandFrame(did, values); last = values
                }
                frame++
                val deadlineMs = frame * intervalMs
                val sleepMs = deadlineMs - (System.nanoTime() - t0) / 1_000_000
                if (sleepMs > 0) {
                    try { Thread.sleep(sleepMs) }
                    catch (e: InterruptedException) { return }
                } else {
                    // Behind schedule: skip missed frames, don't burst.
                    frame = ((System.nanoTime() - t0) / 1_000_000) / intervalMs + 1
                }
            }
        } catch (e: Exception) {
            LeproClient.error = e.message
        } finally {
            if (running) { running = false; currentName = null
                stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        }
    }

    private fun colorAt(steps: List<AnimStep>, speed: Double,
                        posMs: Double): Map<String, Any> {
        var acc = 0.0
        for (i in steps.indices) {
            val step = steps[i]
            val durMs = max(0.1, step.duration) / speed * 1000.0
            if (posMs < acc + durMs || i == steps.lastIndex) {
                val next = steps[(i + 1) % steps.size]
                val t = min(1.0, max(0.0, (posMs - acc) / durMs))
                // ease (smoothstep) suits breathing/sunset; linear keeps
                // constant hue velocity for rainbow (no pulsing at steps).
                val e = when {
                    !step.fade -> 0.0
                    step.ease -> t * t * (3 - 2 * t)
                    else -> t
                }
                val color = lerpColor(step.color,
                    if (step.fade) next.color else step.color, e)
                var bright = step.brightness +
                    ((if (step.fade) next.brightness else step.brightness)
                        - step.brightness) * e
                if (step.flicker) bright *= Random.nextDouble(0.72, 1.0)
                return Protocol.colorPayload(color, max(1.0, bright))
            }
            acc += durMs
        }
        val s0 = steps[0]
        return Protocol.colorPayload(s0.color, max(1.0, s0.brightness))
    }

    private fun lerpColor(c1: Int, c2: Int, t: Double): Int {
        val hsv1 = FloatArray(3); val hsv2 = FloatArray(3)
        Color.colorToHSV(c1, hsv1); Color.colorToHSV(c2, hsv2)
        var dh = hsv2[0] - hsv1[0]
        if (dh > 180) dh -= 360 else if (dh < -180) dh += 360
        return Color.HSVToColor(floatArrayOf(
            (hsv1[0] + dh * t.toFloat() + 360) % 360,
            hsv1[1] + (hsv2[1] - hsv1[1]) * t.toFloat(),
            hsv1[2] + (hsv2[2] - hsv1[2]) * t.toFloat()))
    }

    private fun buildNotification(name: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL, "アニメーション", NotificationManager.IMPORTANCE_LOW))
        val stopIntent = PendingIntent.getService(this, 0,
            Intent(this, AnimService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val openIntent = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("Lepro アニメーション実行中")
            .setContentText(name)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "停止", stopIntent).build())
            .setOngoing(true).build()
    }

    companion object {
        const val ACTION_STOP = "dev.imifun.leprocontroller.STOP_ANIM"
        private const val CHANNEL = "animation"
        private const val NOTIF_ID = 1
        @Volatile var currentName: String? = null

        fun start(ctx: Context, did: String, anim: Animation) {
            val intent = Intent(ctx, AnimService::class.java)
                .putExtra("did", did).putExtra("animation", anim.toJson().toString())
            ctx.startForegroundService(intent)
        }
        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, AnimService::class.java).setAction(ACTION_STOP))
        }
    }
}
