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

@Composable internal fun BridgeEchoEditor(manager: DeviceManager, p: DeviceProfile, s: SessionView, mode: Int) {
    val config = BridgeEchoRules.read(s.status, mode)
    val rxGuardConfig = RxGuardRules.read(s.status, mode)
    var open by remember(p.id, mode) { mutableStateOf(false) }
    val ready = s.connected && !s.maintenance
    Section("模拟桥接伪回波 · ${if (mode == 1) "公网直连" else "网络中继"}") {
        if (config == null) {
            Text("当前固件不支持伪回波功能，请升级配套固件。", color = secondary)
        } else {
            val be = s.status.optJSONObject("bridge_echo")
            val state = be?.optString("state").orEmpty()
            val remaining = be?.optInt("remaining_ms", 0) ?: 0
            val active = s.status.value("intercom.mode").toIntOrNull() == mode
            val bridgeReady = s.status.value("bridge.active") == "1"
            val live = active && state.isNotBlank() && state != "idle"
            val stateLabel = when (state) {
                "waiting" -> "等待发回波"
                "keyed" -> "回波发射中"
                "settle" -> "消抖保护中"
                else -> state
            }
            val statusText = when {
                live -> "$stateLabel" + if (remaining > 0) " · ${remaining} ms" else ""
                !config.enabled -> "已关闭"
                !active || !bridgeReady -> "已启用 · 模拟桥接未就绪"
                else -> "已启用 · 待命（延时 ${config.delayMs} ms / 时长 ${config.durationMs} ms）"
            }
            Text(statusText, color = if (live) amber else secondary)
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
                    "提示：当前同时开启了防回波与伪回波。固件已隔离伪回波释放不误触发防回波；若桥接物理中继台建议关闭伪回波避免乒乓。",
                    color = amber,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                "仅模拟桥接就绪时生效。收到手台信号松键后等待延时，发射纯空白载波回波；任何真实语音均立即打断回波。两种模式分别保存。",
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
                            "注意：当前模式同时启用了“发射后接收抑制（防回波）”。固件已隔离伪回波释放不会误触发防回波，但对接物理中继台时建议关闭伪回波避免乒乓。",
                            color = amber,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Text(
                        "收到有效手台模拟信号并正常松键后，等待“回波延时”再发射纯空白载波“回波时长”；发完自带 150 ms 消抖防自激，且任何网络来话、手台再讲话或本地 PTT 均会立即打断回波。",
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
