package dev.imifun.leprocontroller

import android.graphics.Color
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

/** Protocol ported from the working web client (lepro_protocol.py), which is
 *  based on the MIT-licensed Wheemer/lepro-cloud integration. */
object Protocol {
    val REGIONS = linkedMapOf(
        "north_america" to "api-na-iot.lepro.com",
        "europe" to "api-eu-iot.lepro.com",
        "far_east" to "api-fe-iot.lepro.com",
    )
    const val REGION_DISCOVERY_HOST = "api-iot.lepro.com"
    const val APP_NAME = "Lepro"
    const val APP_VERSION = "1.0.9.269"
    const val MIN_KELVIN = 2700
    const val MAX_KELVIN = 6500

    fun persistentMac(account: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(("lepro-client:" + account.trim().lowercase()).toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.substring(0, 16)
    }

    fun topicSet(did: String) = "le/$did/prp/set"
    fun topicGet(did: String) = "le/$did/prp/get"
    fun subscriptionTopics(did: String) =
        listOf("rpt", "getr", "setr", "dsr/app/getr").map { "le/$did/prp/$it" }

    fun setPayload(values: Map<String, Any>): String =
        JSONObject().put("id", Random.nextInt(1_000_000_000))
            .put("d", JSONObject(values)).toString()

    fun getPayload(): String = JSONObject().put("id", Random.nextInt(1_000_000_000))
        .put("d", org.json.JSONArray(listOf("online", "d1", "d2", "d3", "d4", "d5"))).toString()

    fun clampBrightness(level: Double) = max(10, min(1000, level.roundToInt()))
    fun pctToBrightness(pct: Double) = clampBrightness(max(0.0, min(100.0, pct)) * 10)
    fun kelvinToTemp(kelvin: Double): Int {
        val k = max(MIN_KELVIN.toDouble(), min(MAX_KELVIN.toDouble(), kelvin))
        return ((k - MIN_KELVIN) / (MAX_KELVIN - MIN_KELVIN) * 1000).roundToInt()
    }
    fun tempToKelvin(value: Int): Int =
        (MIN_KELVIN + max(0, min(1000, value)) / 1000.0 * (MAX_KELVIN - MIN_KELVIN)).roundToInt()

    fun hsvToLepro(h: Double, s: Double, v: Double): String {
        val parts = listOf(
            max(0.0, min(360.0, h)).roundToInt(),
            max(0.0, min(1000.0, s)).roundToInt(),
            max(0.0, min(1000.0, v)).roundToInt(),
        )
        return parts.joinToString("") { "%04X".format(it) }
    }

    fun rgbToLeproHsv(r: Int, g: Int, b: Int, brightness: Int): String {
        val hsv = FloatArray(3)
        Color.RGBToHSV(r, g, b, hsv)
        return hsvToLepro(hsv[0].toDouble(), hsv[1] * 1000.0, brightness.toDouble())
    }

    fun parseLeproHsv(value: String?): Triple<Int, Int, Int>? {
        if (value == null || !Regex("^[0-9a-fA-F]{12}$").matches(value)) return null
        val hsv = (0 until 3).map { value.substring(it * 4, it * 4 + 4).toInt(16) }
        if (hsv[0] > 360 || hsv[1] > 1000 || hsv[2] > 1000) return null
        return Triple(hsv[0], hsv[1], hsv[2])
    }

    fun leproHsvToColor(value: String?): Int? {
        val hsv = parseLeproHsv(value) ?: return null
        return Color.HSVToColor(floatArrayOf(hsv.first.toFloat(), hsv.second / 1000f, 1f))
    }

    fun onPayload(on: Boolean): Map<String, Any> = mapOf("d1" to if (on) 1 else 0)
    fun whitePayload(brightness: Int, kelvin: Double): Map<String, Any> = mapOf(
        "d2" to 0, "d3" to clampBrightness(brightness.toDouble()), "d4" to kelvinToTemp(kelvin))
    fun colorPayload(r: Int, g: Int, b: Int, brightness: Int): Map<String, Any> = mapOf(
        "d2" to 1, "d5" to rgbToLeproHsv(r, g, b, clampBrightness(brightness.toDouble())))
    fun colorPayload(color: Int, brightnessPct: Double): Map<String, Any> =
        colorPayload(Color.red(color), Color.green(color), Color.blue(color),
            pctToBrightness(brightnessPct))
}

data class AnimStep(var color: Int, var brightness: Double, var duration: Double,
                    var fade: Boolean, var flicker: Boolean = false, var ease: Boolean = true)
data class Animation(var name: String, var loop: Boolean = true, var speed: Double = 1.0,
                     var rate: Double = 3.0, val steps: MutableList<AnimStep> = mutableListOf()) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name); put("loop", loop); put("speed", speed); put("rate", rate)
        put("steps", org.json.JSONArray().apply {
            steps.forEach { s -> put(JSONObject().apply {
                put("color", "#%06x".format(s.color and 0xFFFFFF))
                put("brightness", s.brightness); put("duration", s.duration)
                put("transition", if (s.fade) "fade" else "step")
                put("ease", s.ease)
                if (s.flicker) put("effect", "flicker")
            }) }
        })
    }
    companion object {
        fun fromJson(o: JSONObject): Animation {
            val a = Animation(o.optString("name", "アニメーション"),
                o.optBoolean("loop", true), o.optDouble("speed", 1.0), o.optDouble("rate", 3.0))
            val arr = o.optJSONArray("steps") ?: return a
            for (i in 0 until arr.length()) {
                val s = arr.getJSONObject(i)
                a.steps.add(AnimStep(
                    Color.parseColor(s.optString("color", "#7fd4ff")),
                    s.optDouble("brightness", 100.0), s.optDouble("duration", 2.0),
                    s.optString("transition", "fade") == "fade",
                    s.optString("effect") == "flicker",
                    // Default true only for old saved animations; presets
                    // that need constant velocity set ease=false and it
                    // must survive the JSON round-trip to AnimService.
                    s.optBoolean("ease", true)))
            }
            return a
        }
    }
}

object Presets {
    fun all(): List<Animation> = listOf(
        Animation("呼吸（水色）", rate = 5.0, steps = mutableListOf(
            AnimStep(0x7FD4FF, 90.0, 3.0, true), AnimStep(0x7FD4FF, 15.0, 3.0, true))),
        Animation("虹色サイクル", rate = 5.0, steps = listOf(
            0xFF4040, 0xFF9A3D, 0xFFE93D, 0x4DFF6A, 0x3DC8FF, 0x5A5AFF, 0xC44DFF
        // Linear (ease=false) + 4s/step: at 5fps the hue moves only
        // ~2.5deg/frame with constant velocity (no pulsing at steps).
        ).map { AnimStep(it, 100.0, 4.0, true, ease = false) }.toMutableList()),
        Animation("夕焼け", rate = 5.0, steps = mutableListOf(
            AnimStep(0xFFD9A0, 100.0, 6.0, true), AnimStep(0xFF8C42, 70.0, 6.0, true),
            AnimStep(0xD6455A, 40.0, 6.0, true), AnimStep(0x3A3A6E, 20.0, 6.0, true))),
        Animation("キャンドル", rate = 5.0, steps = mutableListOf(
            AnimStep(0xFFB45E, 80.0, 30.0, false, flicker = true))),
    )
}
