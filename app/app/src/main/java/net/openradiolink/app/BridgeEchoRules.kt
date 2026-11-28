package net.openradiolink.app

import java.math.BigDecimal
import java.math.RoundingMode
import org.json.JSONObject

internal object BridgeEchoRules {
    const val MIN_MS = 1
    const val MAX_MS = 5000

    data class Config(val enabled: Boolean, val delayMs: Int, val durationMs: Int)

    fun read(status: JSONObject, mode: Int): Config? {
        if (mode !in 1..2) return null
        val root = status.optJSONObject("bridge_echo") ?: return null
        if (root.optInt("version", 0) != 1) return null
        val c = root.optJSONObject(if (mode == 1) "p2p" else "relay") ?: return null
        val en = c.optInt("en", -1)
        val delayMs = c.optInt("delay_ms", 0)
        val durationMs = c.optInt("dur_ms", 0)
        if (en !in 0..1 || delayMs !in MIN_MS..MAX_MS || durationMs !in MIN_MS..MAX_MS) return null
        return Config(en == 1, delayMs, durationMs)
    }

    fun parseMs(text: String, milliseconds: Boolean, label: String = "时间"): Int {
        val s = text.trim()
        require((if (milliseconds) Regex("[0-9]+") else Regex("[0-9]+(?:\\.[0-9]{1,3})?")).matches(s)) {
            label + if (milliseconds) "请输入整数毫秒" else "请输入秒数，最多三位小数"
        }
        val value = BigDecimal(s).multiply(if (milliseconds) BigDecimal.ONE else BigDecimal(1000))
        require(value >= BigDecimal(MIN_MS) && value <= BigDecimal(MAX_MS)) {
            "${label}须为 1–5000 毫秒（0.001–5 秒）"
        }
        return value.intValueExact()
    }

    fun format(ms: Int, milliseconds: Boolean): String =
        if (milliseconds) ms.toString()
        else BigDecimal(ms).movePointLeft(3).setScale(3, RoundingMode.UNNECESSARY).toPlainString()

    fun encode(c: Config): String {
        require(c.delayMs in MIN_MS..MAX_MS) { "回波延时须为 1–5000 毫秒" }
        require(c.durationMs in MIN_MS..MAX_MS) { "回波时长须为 1–5000 毫秒" }
        return "${if (c.enabled) 1 else 0},${c.delayMs},${c.durationMs}"
    }

    fun key(mode: Int): String {
        require(mode in 1..2)
        return if (mode == 1) "bridge_echo_p2p" else "bridge_echo_relay"
    }
}
