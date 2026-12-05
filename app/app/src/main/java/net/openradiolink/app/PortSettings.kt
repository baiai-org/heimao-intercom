package net.openradiolink.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONObject

data class BoardPorts(
    val http: Int = 80,
    val https: Int = 443,
    val p2p: Int = 54321,
    val activeHttp: Int = http,
    val activeHttps: Int = https,
    val apFallback: Boolean = false,
)

data class PortApplyResult(
    val ports: BoardPorts,
    val restarting: Boolean,
    val p2pRestarted: Boolean,
)

object PortRules {
    const val DEFAULT_HTTP = 80
    const val DEFAULT_HTTPS = 443
    const val DEFAULT_P2P = 54321
    const val MIN_P2P = 1024

    fun fromStatus(status: JSONObject): BoardPorts {
        val obj = status.optJSONObject("ports") ?: return BoardPorts()
        val http = obj.optInt("http", DEFAULT_HTTP).coerceIn(1, 65535)
        val https = obj.optInt("https", DEFAULT_HTTPS).coerceIn(1, 65535)
        val p2p = obj.optInt("p2p", DEFAULT_P2P).coerceIn(MIN_P2P, 65535)
        val activeHttp = obj.optInt("active_http", http).coerceIn(1, 65535)
        val activeHttps = obj.optInt("active_https", https).coerceIn(1, 65535)
        return BoardPorts(
            http = http,
            https = https,
            p2p = p2p,
            activeHttp = activeHttp,
            activeHttps = activeHttps,
            apFallback = obj.optBoolean("ap_fallback", false),
        )
    }

    fun fromReply(reply: JSONObject): PortApplyResult {
        val http = reply.optInt("http", DEFAULT_HTTP).coerceIn(1, 65535)
        val https = reply.optInt("https", DEFAULT_HTTPS).coerceIn(1, 65535)
        val p2p = reply.optInt("p2p", DEFAULT_P2P).coerceIn(MIN_P2P, 65535)
        val activeHttp = reply.optInt("active_http", http).coerceIn(1, 65535)
        val activeHttps = reply.optInt("active_https", https).coerceIn(1, 65535)
        return PortApplyResult(
            ports = BoardPorts(
                http = http,
                https = https,
                p2p = p2p,
                activeHttp = activeHttp,
                activeHttps = activeHttps,
                apFallback = reply.optBoolean("ap_fallback", false),
            ),
            restarting = reply.optBoolean("restarting", false),
            p2pRestarted = reply.optBoolean("p2p_restarted", false),
        )
    }

    fun validate(httpText: String, httpsText: String, p2pText: String): Triple<Int, Int, Int> {
        val http = httpText.trim().toIntOrNull()
        require(http != null && http in 1..65535) { "HTTP 端口须为 1–65535 的整数" }
        val https = httpsText.trim().toIntOrNull()
        require(https != null && https in 1..65535) { "HTTPS 端口须为 1–65535 的整数" }
        require(http != https) { "HTTP 与 HTTPS 端口不能相同" }
        val p2p = p2pText.trim().toIntOrNull()
        require(p2p != null && p2p in MIN_P2P..65535) { "公网直连 P2P 端口须为 1024–65535 的整数" }
        return Triple(http, https, p2p)
    }

    fun webPanelUrl(endpointAddress: String, ports: BoardPorts): String {
        val parsed = runCatching { EndpointAddress.parse(endpointAddress) }.getOrNull() ?: return ""
        return parsed.newBuilder()
            .scheme("https")
            .port(ports.activeHttps)
            .encodedPath("/")
            .build()
            .toString()
    }

    fun migrateEndpoint(endpoint: AccessPoint, previous: BoardPorts, next: BoardPorts): AccessPoint? {
        if (endpoint.mode == "SETUP") return null
        val url = runCatching { EndpointAddress.parse(endpoint.address) }.getOrNull() ?: return null
        val isHttps = url.scheme == "https"
        val oldExpected = if (isHttps) previous.activeHttps else previous.activeHttp
        val newPort = if (isHttps) next.activeHttps else next.activeHttp
        if (endpoint.mode == "PUBLIC" && url.port != oldExpected) return null
        if (url.port == newPort) return null
        val updated = url.newBuilder().port(newPort).build().toString()
        return endpoint.copy(address = updated)
    }
}

@Composable
internal fun ServicePortsSection(
    manager: DeviceManager,
    p: DeviceProfile,
    s: SessionView,
    confirm: (String, () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val livePorts = remember(s.status) { PortRules.fromStatus(s.status) }
    var httpInput by remember(p.id) { mutableStateOf(livePorts.http.toString()) }
    var httpsInput by remember(p.id) { mutableStateOf(livePorts.https.toString()) }
    var p2pInput by remember(p.id) { mutableStateOf(livePorts.p2p.toString()) }
    var dirty by remember(p.id) { mutableStateOf(false) }
    var saving by remember(p.id) { mutableStateOf(false) }
    var feedback by remember(p.id) { mutableStateOf("") }

    LaunchedEffect(livePorts) {
        if (!dirty) {
            httpInput = livePorts.http.toString()
            httpsInput = livePorts.https.toString()
            p2pInput = livePorts.p2p.toString()
        }
    }

    Section("服务端口（管理面板与通信接口）") {
        if (!s.customPortsSupported) {
            Text("连接 r11-152 及以上固件后，可在此自定义 HTTP/HTTPS 管理面板与 P2P 通信端口。", color = secondary)
            return@Section
        }
        Text(
            "当前生效：HTTP ${livePorts.activeHttp} · HTTPS ${livePorts.activeHttps} · P2P UDP ${livePorts.p2p}" +
                if (livePorts.apFallback) "（AP 配网模式临时使用 80/443）" else "",
            color = secondary,
        )
        val webUrl = remember(p.endpoint().address, livePorts) { PortRules.webPanelUrl(p.endpoint().address, livePorts) }
        if (webUrl.isNotBlank()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("网页管理面板", webUrl))
                    manager.message("已复制网页管理面板地址：$webUrl")
                }) { Text("复制网页地址") }
                TextButton(onClick = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(webUrl)))
                    }.onFailure { manager.message("无法打开浏览器") }
                }) { Text("浏览器打开面板") }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedTextField(
                value = httpInput,
                onValueChange = { httpInput = it.filter(Char::isDigit).take(5); dirty = true; feedback = "" },
                label = { Text("HTTP") },
                singleLine = true,
                enabled = !saving,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = httpsInput,
                onValueChange = { httpsInput = it.filter(Char::isDigit).take(5); dirty = true; feedback = "" },
                label = { Text("HTTPS") },
                singleLine = true,
                enabled = !saving,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = p2pInput,
                onValueChange = { p2pInput = it.filter(Char::isDigit).take(5); dirty = true; feedback = "" },
                label = { Text("P2P UDP") },
                singleLine = true,
                enabled = !saving,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
        }
        Text(
            "默认 80 / 443 / 54321。修改 HTTP/HTTPS 后手台将短暂热切换并自动按新端口重连；AP 配网模式始终保持 80/443 防失联。",
            color = secondary,
            style = MaterialTheme.typography.bodySmall,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    val parsed = runCatching { PortRules.validate(httpInput, httpsInput, p2pInput) }
                        .getOrElse { feedback = it.message.orEmpty(); return@Button }
                    val (h, hs, p2p) = parsed
                    val willRestart = h != livePorts.http || hs != livePorts.https
                    val runSave = {
                        saving = true
                        feedback = "正在保存端口配置…"
                        manager.action(p.id) {
                            try {
                                val result = savePorts(h, hs, p2p)
                                dirty = false
                                feedback = if (result.restarting) "端口已保存，正在切换并重连…" else "端口配置已保存"
                                manager.applyPortChange(p.id, livePorts, result)
                            } catch (e: Exception) {
                                feedback = e.message ?: "保存失败"
                            } finally {
                                saving = false
                            }
                        }
                        Unit
                    }
                    if (willRestart) {
                        confirm("确认将服务端口修改为 HTTP $h / HTTPS $hs / P2P $p2p？修改后管理服务将短暂重启并自动按新端口重连。", runSave)
                    } else {
                        runSave()
                    }
                },
                enabled = s.connected && !s.maintenance && !saving,
            ) { Text(if (saving) "保存中…" else "保存并应用") }
            OutlinedButton(
                onClick = {
                    confirm("确认恢复默认端口（HTTP 80 / HTTPS 443 / P2P 54321）？") {
                        saving = true
                        feedback = "正在恢复默认端口…"
                        manager.action(p.id) {
                            try {
                                val result = resetPorts()
                                dirty = false
                                feedback = if (result.restarting) "已恢复默认端口，正在重连…" else "已恢复默认端口"
                                manager.applyPortChange(p.id, livePorts, result)
                            } catch (e: Exception) {
                                feedback = e.message ?: "恢复失败"
                            } finally {
                                saving = false
                            }
                        }
                    }
                },
                enabled = s.connected && !s.maintenance && !saving,
            ) { Text("恢复默认") }
        }
        if (feedback.isNotBlank()) Text(feedback, color = secondary)
    }
}
