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
        val c = root.optJSONObject(modeField(mode)) ?: return null
        return readConfig(c)
    }

    private fun modeField(mode: Int): String = if (mode == 1) "p2p" else "relay"

    private fun readConfig(c: JSONObject): Config? {
        val en = c.optInt("en", -1)
        val delayMs = c.optInt("delay_ms", 0)
        val durationMs = c.optInt("dur_ms", 0)
        if (en !in 0..1 || delayMs !in MIN_MS..MAX_MS || durationMs !in MIN_MS..MAX_MS) return null
        return Config(en == 1, delayMs, durationMs)
    }

    fun confirmed(response: JSONObject, freshStatus: JSONObject?, mode: Int): Config? {
        if (mode !in 1..2) return null
        if (!response.has("bridge_echo_config")) return freshStatus?.let { read(it, mode) }
        val saved = response.optJSONObject("bridge_echo_config") ?: return null
        return readConfig(saved).takeIf { saved.optInt("mode") == mode }
    }

    fun withConfig(status: JSONObject, mode: Int, config: Config): JSONObject {
        val updated = JSONObject(status.toString())
        val root = updated.optJSONObject("bridge_echo") ?: return updated
        val actual = JSONObject().put("en", if (config.enabled) 1 else 0)
            .put("delay_ms", config.delayMs).put("dur_ms", config.durationMs)
        root.put(modeField(mode), actual)
        return updated
    }

    fun lastSummary(status: JSONObject, mode: Int): String? {
        val event = status.optJSONObject("bridge_echo")?.optJSONObject("last") ?: return null
        if (event.optInt("mode") != mode) return null
        val reason = when (event.optString("reason")) {
            "waiting" -> "等待发送"
            "keyed" -> "正在发射"
            "completed" -> "已完成"
            "rx_guard" -> "接收保护中，已跳过"
            "voice_busy" -> "有通联，已取消"
            "rf_carrier" -> "检测到射频载波，已取消"
            "context_changed" -> "模式或桥接状态改变，已取消"
            "disabled" -> "伪回波已关闭"
            "cancelled" -> "已取消"
            "short_rx" -> "接收时间过短，已跳过"
            "rx_aborted" -> "接收话段未正常结束，已跳过"
            else -> "状态未知"
        }
        val delay = (event.opt("actual_delay_ms") as? Number)?.toLong()
        val duration = (event.opt("actual_duration_ms") as? Number)?.toLong()
        return buildString {
            append("最近一次伪回波 · ").append(reason)
            if (delay != null) append(" · 实际延时 ").append(delay).append(" ms")
            if (duration != null) append(" · 实际时长 ").append(duration).append(" ms")
        }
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
