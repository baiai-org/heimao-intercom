package net.openradiolink.app

import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import org.json.JSONObject

internal data class GainSpec(
    val minRaw: Int,
    val maxRaw: Int,
    val minDb: Int,
    val maxDb: Int,
    val allowOff: Boolean,
)

internal object RadioUiRules {
    private const val LEGACY_RF_RSSI_DBM_OFFSET = -137

    private val gainSpecs = mapOf(
        "txgain" to GainSpec(1, 255, -24, 24, false),
        "ntxgain" to GainSpec(1, 255, -24, 24, false),
        "bgtx" to GainSpec(0, 64, -24, 12, true),
        "gain" to GainSpec(1, 255, -24, 24, false),
        "rxnetgain" to GainSpec(0, 255, -24, 24, true),
    )

    fun gainSpec(key: String): GainSpec? = gainSpecs[key]

    fun rawToGainDb(key: String, raw: Int): Int? {
        val spec = gainSpecs[key] ?: return 0
        if (raw <= 0) return if (spec.allowOff) null else spec.minDb
        return (20.0 * log10(raw / 16.0)).roundToInt().coerceIn(spec.minDb, spec.maxDb)
    }

    fun gainDbToRaw(key: String, db: Int?): Int {
        val spec = gainSpecs[key] ?: return 16
        if (db == null) return if (spec.allowOff) 0 else spec.minRaw.coerceAtLeast(1)
        val clamped = db.coerceIn(spec.minDb, spec.maxDb)
        val raw = (16.0 * 10.0.pow(clamped / 20.0)).roundToInt()
        return raw.coerceIn(if (spec.allowOff) 1 else spec.minRaw, spec.maxRaw)
    }

    fun formatGainDb(db: Int?): String = when {
        db == null -> "关闭"
        db > 0 -> "+$db dB"
        else -> "$db dB"
    }

    fun displayGainDb(key: String, value: String): String {
        val raw = value.toIntOrNull() ?: return "等待更新"
        if (key == "micgain") return formatGainDb(raw * 6)
        if (key !in gainSpecs) return value
        return formatGainDb(rawToGainDb(key, raw))
    }

    /** Returns Pair(valid, dbOrNullForOff). */
    fun parseGainDbInput(key: String, text: String): Pair<Boolean, Int?> {
        val spec = gainSpecs[key] ?: return false to null
        val cleaned = text.trim().lowercase().removeSuffix("db").trim()
        if (cleaned.isEmpty()) return false to null
        if (spec.allowOff && (cleaned == "关闭" || cleaned == "关" || cleaned == "off")) {
            return true to null
        }
        val num = cleaned.toDoubleOrNull() ?: return false to null
        if (!num.isFinite()) return false to null
        return true to num.roundToInt().coerceIn(spec.minDb, spec.maxDb)
    }

    fun effectiveRfSignal(
        connected: Boolean,
        activity: RadioActivityState,
        http: TimedRfSignal?,
    ): TimedRfSignal? {
        if (!connected) return null
        // HTTP activity, WebSocket and PTT acknowledgements share the board's sample order.
        // Once they supply an RF reading, keep even an unavailable one authoritative.
        val sample = activity.sample?.rfSignal
        if (sample != null && (sample.hasBoardDbm || (sample.rssi ?: -1) >= 0)) {
            return TimedRfSignal(sample, activity.receivedAt)
        }
        return http
    }

    fun formatRfDbm(signal: RfSignalSample?, transmitting: Boolean): String {
        if (transmitting) return "TX"
        val dbm = if (signal?.hasBoardDbm == true) signal.boardDbm
            else signal?.rssi?.takeIf { it >= 0 }?.plus(LEGACY_RF_RSSI_DBM_OFFSET)
        return dbm?.let { "≈ $it dBm" } ?: "-- dBm"
    }

    fun rfMeterFraction(rssi: Int?, transmitting: Boolean): Float {
        if (transmitting || rssi == null || rssi < 0) return 0f
        return (rssi / 120f).coerceIn(0f, 1f)
    }

    fun txTimeoutSeconds(radio: JSONObject): Int? {
        val seconds = radio.opt("tx_timeout_s") as? Number ?: return null
        return seconds.toInt().takeIf { it in 5..600 && it.toDouble() == seconds.toDouble() }
    }

    fun frequencyGridHz(radio:JSONObject):Int = if(radio.optInt("freq_grid_hz")==500)500 else 12500
    fun frequency(text:String,min:String,max:String,gridHz:Int=12500):String {
        require(Regex("\\d+(?:\\.\\d*)?").matches(text.trim())){"请输入有效的 MHz 频率"}
        val value=text.trim().toBigDecimalOrNull() ?: error("请输入有效的 MHz 频率")
        val lower=min.toBigDecimalOrNull() ?: error("尚未读取模块频率范围")
        val upper=max.toBigDecimalOrNull() ?: error("尚未读取模块频率范围")
        require(value>=lower && value<=upper){"频率应为 $min–$max MHz"}
        val grid=BigDecimal(if(gridHz==500)"0.0005" else "0.0125")
        require(value.remainder(grid).compareTo(BigDecimal.ZERO)==0){"频率需符合 ${if(gridHz==500)"0.5" else "12.5"} kHz 设置分辨率"}
        return exactFrequency(value)
    }
    fun displayFrequency(value:String):String = value.toBigDecimalOrNull()?.takeIf{it>BigDecimal.ZERO}
        ?.let{exactFrequency(it)} ?: "—.————"
    private fun exactFrequency(value:BigDecimal):String = value.setScale(4,RoundingMode.HALF_UP).toPlainString()
    fun displayGain(value:String):String = value.toIntOrNull()?.let{
        BigDecimal(it).divide(BigDecimal(16),2,RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()+"×"
    } ?: value
    fun stepFrequency(text:String,deltaHz:Int,min:String,max:String,gridHz:Int):String {
        val current=frequency(text,min,max,gridHz).toBigDecimal()
        return frequency(current.add(BigDecimal(deltaHz).movePointLeft(6)).toPlainString(),min,max,gridHz)
    }
    fun nameError(name:String):String? = if(name.isBlank())"请输入信道名称" else if(name.toByteArray(Charsets.UTF_8).size>23)"名称最多 23 个 UTF-8 字节" else null
    // Indices shift when a channel is removed. Favorites follow its contents instead.
    fun channelKey(c:JSONObject):String= listOf("name","band","rx","tx","bw","sq","vol","pwr","txt","rxt")
        .joinToString("|"){key->"${c.value(key).length}:${c.value(key)}"}
    fun parameterError(key:String,value:String):String? {
        if (key == "tx_timeout_s" && (value.length !in 1..3 || value.any { it !in '0'..'9' } || value.toIntOrNull() !in 5..600)) {
            return "请输入 5–600 的整数秒"
        }
        val range=when(key){"sq"->0..8;"vol"->1..8;"spk_vol"->0..7;"gain","txgain","ntxgain"->1..255;"bgtx"->0..64;"rxnetgain"->0..255;"micgain"->0..7;"adcvol"->0..255;"ix_room"->1000..9999;else->if(key.startsWith("eq_"))-12..6 else null}
        return if(range!=null && value.toIntOrNull()?.let{it in range}!=true)"请输入 ${range.first}–${range.last} 的整数" else null
    }
}
