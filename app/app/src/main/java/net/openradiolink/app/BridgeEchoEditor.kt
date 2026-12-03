@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package net.openradiolink.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val BRIDGE_ECHO_GUARD_NOTE =
    "接收保护期间伪回波让行，本次跳过后不补发。伪回波释放只进入自身消抖，不启动接收保护。"

@Composable internal fun BridgeEchoEditor(manager: DeviceManager, p: DeviceProfile, s: SessionView, mode: Int) {
    val config = BridgeEchoRules.read(s.status, mode)
    val echoStatus = s.status.optJSONObject("bridge_echo")
    val rxGuardConfig = RxGuardRules.read(s.status, mode)
    var open by remember(p.id, mode) { mutableStateOf(false) }
    val ready = s.connected && !s.maintenance
    Section("模拟桥接伪回波 · ${if (mode == 1) "公网直连" else "网络中继"}") {
        if (config == null) {
            Text("当前固件不支持伪回波功能，请升级配套固件。", color = secondary)
        } else {
            val state = echoStatus?.optString("state").orEmpty()
            val remaining = echoStatus?.optInt("remaining_ms", 0) ?: 0
            val active = s.status.value("intercom.mode").toIntOrNull() == mode
            val bridgeReady = s.status.value("bridge.active") == "1"
            val guardActive = active && (s.status.optJSONObject("rx_guard")?.optInt("blocked") ?: 0) != 0
            val live = active && state.isNotBlank() && state != "idle"
            val stateLabel = when (state) {
                "waiting" -> "等待发回波"
                "keyed" -> "回波发射中"
                "settle" -> "消抖保护中"
                else -> state
            }
            val statusText = when {
                !config.enabled -> "已关闭"
                guardActive -> "接收保护中 · 伪回波暂停"
                live -> "$stateLabel" + if (remaining > 0) " · ${remaining} ms" else ""
                !active || !bridgeReady -> "已启用 · 模拟桥接未就绪"
                else -> "已启用 · 待命（延时 ${config.delayMs} ms / 时长 ${config.durationMs} ms）"
            }
            Text(statusText, color = if (config.enabled && (live || guardActive)) amber else secondary)
            BridgeEchoRules.lastSummary(s.status, mode)?.let {
                Text(it, color = secondary, style = MaterialTheme.typography.bodySmall)
            }
            SettingRow(
                "纯空白载波回波",
                if (config.enabled) "${config.delayMs} ms / ${config.durationMs} ms" else "关闭",
                enabled = ready,
            ) {
                manager.pttUp(p.id)
                open = true
            }
            if (config.enabled && rxGuardConfig?.enabled == true) {
                Text(
                    BRIDGE_ECHO_GUARD_NOTE,
                    color = amber,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                "仅模拟桥接就绪时生效。公网直连和网络中继各自保存设置。",
                color = secondary,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    if (open && config != null) {
        var enabled by remember { mutableStateOf(config.enabled) }
        var inMs by remember { mutableStateOf(true) }
        var delayText by remember { mutableStateOf(BridgeEchoRules.format(config.delayMs, true)) }
        var durText by remember { mutableStateOf(BridgeEchoRules.format(config.durationMs, true)) }
        var saving by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf("") }
        LaunchedEffect(ready) { if (!ready) open = false }
        GlassModalBottomSheet(
            onDismissRequest = { if (!saving) open = false },
        ) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 22.dp).padding(bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("模拟桥接伪回波", style = MaterialTheme.typography.headlineSmall)
                Text("${if (mode == 1) "公网直连" else "网络中继"} · 纯空白载波（1–5000 ms）", color = secondary)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LiquidSwitch(enabled, { enabled = it; error = "" }, enabled = !saving, activeColor = blue)
                        Text("启用伪回波", Modifier.padding(start = 10.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = {
                                runCatching {
                                    val d = BridgeEchoRules.parseMs(delayText, inMs, "回波延时")
                                    val t = BridgeEchoRules.parseMs(durText, inMs, "回波时长")
                                    val next = !inMs
                                    delayText = BridgeEchoRules.format(d, next)
                                    durText = BridgeEchoRules.format(t, next)
                                    inMs = next
                                    error = ""
                                }.onFailure { error = it.message ?: "时间无效" }
                            },
                            enabled = !saving,
                        ) { Text(if (inMs) "切换为秒 (0.001–5 s)" else "切换为毫秒 (1–5000 ms)") }
                    }
                    OutlinedTextField(
                        delayText,
                        { delayText = it; error = "" },
                        label = { Text(if (inMs) "回波延时 · 毫秒" else "回波延时 · 秒") },
                        supportingText = { Text(if (inMs) "1–5000 整数毫秒" else "0.001–5.000 秒") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = if (inMs) KeyboardType.Number else KeyboardType.Decimal),
                        enabled = !saving,
                        isError = error.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf(50, 200, 500, 1000, 2000).forEach { v ->
                            TextButton(
                                onClick = { delayText = BridgeEchoRules.format(v, inMs); error = "" },
                                enabled = !saving,
                                modifier = Modifier.weight(1f),
                            ) { Text(if (v < 1000) "${v}ms" else "${v / 1000}s") }
                        }
                    }
                    OutlinedTextField(
                        durText,
                        { durText = it; error = "" },
                        label = { Text(if (inMs) "回波时长 · 毫秒" else "回波时长 · 秒") },
                        supportingText = { Text(if (inMs) "1–5000 整数毫秒" else "0.001–5.000 秒") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = if (inMs) KeyboardType.Number else KeyboardType.Decimal),
                        enabled = !saving,
                        isError = error.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf(50, 150, 300, 500, 1000).forEach { v ->
                            TextButton(
                                onClick = { durText = BridgeEchoRules.format(v, inMs); error = "" },
                                enabled = !saving,
                                modifier = Modifier.weight(1f),
                            ) { Text(if (v < 1000) "${v}ms" else "${v / 1000}s") }
                        }
                    }
                    if (enabled && rxGuardConfig?.enabled == true) {
                        Text(
                            BRIDGE_ECHO_GUARD_NOTE,
                            color = amber,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (enabled) {
                        Text("物理中继可能回送载波并重复触发伪回波。", color = amber, style = MaterialTheme.typography.bodySmall)
                    }
                    Text(
                        if (echoStatus?.has("last") == true) {
                            "有效手台信号松键后开始计时，语音和网络尾音收尾完成后才发回空白载波。真实通联优先，会取消本次回波。回波结束后进入独立的 150 ms 消抖。"
                        } else {
                            "当前固件在手台信号松键且语音和网络尾音收尾完成后开始计时，到期发回空白载波。回波结束后进入独立的 150 ms 消抖。"
                        },
                        color = secondary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (error.isNotBlank()) Text(error, color = red)
                }
                Button(
                    onClick = {
                        runCatching {
                            val d = BridgeEchoRules.parseMs(delayText, inMs, "回波延时")
                            val t = BridgeEchoRules.parseMs(durText, inMs, "回波时长")
                            BridgeEchoRules.encode(BridgeEchoRules.Config(enabled, d, t))
                        }.onFailure { error = it.message ?: "设置无效" }.onSuccess { value ->
                            saving = true
                            manager.action(p.id) {
                                try {
                                    set(BridgeEchoRules.key(mode), value)
                                    withContext(Dispatchers.Main) {
                                        open = false
                                        manager.message("伪回波设置已保存")
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    withContext(Dispatchers.Main) { error = e.message ?: "保存失败" }
                                    throw e
                                } finally {
                                    withContext(Dispatchers.Main) { saving = false }
                                }
                            }
                        }
                    },
                    enabled = ready && !saving,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) { Text(if (saving) "正在保存…" else "保存伪回波设置") }
            }
        }
    }
}
