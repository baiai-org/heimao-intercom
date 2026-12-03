@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class,androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package net.openradiolink.app

import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@Composable internal fun RadioHome(
    manager: DeviceManager,
    p: DeviceProfile,
    s: SessionView,
    pttDown: (String) -> Unit,
    open: (String) -> Unit,
    channels: () -> Unit,
    confirm: (String, () -> Unit) -> Unit,
    chooseDevice: () -> Unit,
    onScrolled: (Boolean) -> Unit = {},
) {
    val rawActivity = RadioStateRules.activity(s.connected, s.ptt, s.status, s.activity.sample)
    val latestActivity by rememberUpdatedState(rawActivity)
    val boot = s.activity.sample?.bootId
    var displayed by remember(p.id, boot, s.connected) { mutableStateOf(rawActivity) }
    LaunchedEffect(p.id, boot, s.connected) {
        RadioStateRules.homeCardActivity(snapshotFlow { latestActivity }).collect { displayed = it }
    }
    val activity = if (s.connected && rawActivity == RadioActivity.IDLE && displayed == RadioActivity.RECEIVE) {
        displayed
    } else {
        rawActivity
    }
    LaunchedEffect(activity, s.connected) {
        if (BuildConfig.DEBUG) {
            withFrameNanos { }
            android.util.Log.d("ORL-Activity", "frame=$activity board_us=${s.activity.sample?.sampleUs ?: 0}")
        }
    }
    val dark = LocalRadioDark.current
    val reduced = LocalReducedMotion.current
    val active = activity != RadioActivity.IDLE
    val cardTop by animateColorAsState(
        when (activity) {
            RadioActivity.TRANSMIT -> Color(0xFFEB2F28)
            RadioActivity.RECEIVE -> Color(0xFF1B9648)
            else -> if (reduced && dark) Color(0xFF14161D) else if (reduced) Color.White else if (dark) Color(0xBF181B24) else Color(0xD4FFFFFF)
        },
        animationSpec = tween(260),
        label = "vfoCardTop",
    )
    val cardBottom by animateColorAsState(
        when (activity) {
            RadioActivity.TRANSMIT -> Color(0xFFB91C1C)
            RadioActivity.RECEIVE -> Color(0xFF137235)
            else -> if (reduced && dark) Color(0xFF121318) else if (reduced) Color.White else if (dark) Color(0xB312141B) else Color(0xC2FFFFFF)
        },
        animationSpec = tween(260),
        label = "vfoCardBottom",
    )
    val cardBorderTop by animateColorAsState(
        when (activity) {
            RadioActivity.TRANSMIT -> Color(0x99FCA5A5)
            RadioActivity.RECEIVE -> Color(0x9986EFAC)
            else -> if (dark) Color.White.copy(alpha = 0.20f) else Color.White.copy(alpha = 0.96f)
        },
        animationSpec = tween(260),
        label = "vfoBorderTop",
    )
    val cardBorderBottom by animateColorAsState(
        when (activity) {
            RadioActivity.TRANSMIT -> Color(0x66EF4444)
            RadioActivity.RECEIVE -> Color(0x6622C55E)
            else -> if (dark) Color.White.copy(alpha = 0.06f) else Color(0xFF0F172A).copy(alpha = 0.10f)
        },
        animationSpec = tween(260),
        label = "vfoBorderBottom",
    )
    val cardInk = if (active) Color.White else MaterialTheme.colorScheme.onSurface
    val cardSecondary = if (active) Color.White.copy(alpha = .88f) else secondary
    val cardAccent = if (active) Color.White else blue
    val bandPillFill = if (active) Color.White.copy(alpha = .22f) else MaterialTheme.colorScheme.primaryContainer
    val needleTint = if (active) Color.White else blue
    val statePillInk = if (active) Color.White else secondary
    val statePillFill = if (active) Color.White.copy(alpha = .22f) else insetSurface
    val modeCode = s.status.value("intercom.mode")
    val modeDot = when (modeCode) { "0" -> green; "1" -> violet; "2" -> blue; else -> secondary }

    val pulseAlpha = if (reduced) 1f else {
        val inf = rememberInfiniteTransition(label = "statusPulse")
        inf.animateFloat(
            initialValue = 0.45f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(950, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "dotPulse",
        ).value
    }

    val scroll = rememberScrollState()
    LaunchedEffect(scroll.value) { onScrolled(scroll.value > 12) }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val short = maxHeight < 660.dp || LocalDensity.current.fontScale > 1.15f
        Column(Modifier.fillMaxSize().then(if (short) Modifier.verticalScroll(scroll) else Modifier)) {
            Column(
                (if (short) Modifier else Modifier.weight(1f).verticalScroll(scroll))
                    .padding(horizontal = 18.dp).padding(top = 6.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Handset Switcher Liquid Glass Card
                GlassSurface(onClick = chooseDevice, shape = RoundedCornerShape(20.dp)) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (s.connected && !reduced) {
                                Box(Modifier.size(16.dp).background(green.copy(alpha = 0.24f * pulseAlpha), CircleShape))
                            }
                            Box(Modifier.size(10.dp).background(if (s.connected) green else amber, CircleShape))
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(p.displayName, fontSize = 16.5.sp, lineHeight = 22.sp, fontWeight = FontWeight.Bold)
                            val url = runCatching { EndpointAddress.parse(p.endpoint().address) }.getOrNull()
                            val address = url?.let { it.host + if (it.port == 80 || it.port == 443) "" else ":${it.port}" } ?: p.endpoint().address
                            Text("${p.deviceId.takeLast(6).uppercase()} · ${p.endpoint().label} · $address", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = secondary)
                        }
                        Surface(color = if (s.connected) green.copy(alpha = .14f) else amber.copy(alpha = .15f), shape = RoundedCornerShape(9.dp)) {
                            Text(if (s.connected) "已连接" else "未连接", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = if (s.connected) green else amber, modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp))
                        }
                        Icon(Icons.Outlined.UnfoldMore, "切换电台", modifier = Modifier.size(18.dp), tint = secondary)
                    }
                }
                if (!s.connected || s.phase.isNotBlank()) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 24.dp).clickable { manager.pttUp(p.id) }.padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Icon(if (s.connected) Icons.Outlined.CheckCircle else Icons.Outlined.Schedule, null, tint = if (s.connected) green else amber, modifier = Modifier.size(15.dp))
                            Text(s.phase, color = if (s.connected) green else amber, fontSize = 12.5.sp)
                        }
                        Text(if (s.connected) "点击可复位 PTT" else "等待连接", fontSize = 11.5.sp, color = secondary)
                    }
                }

                // Monumental Liquid Glass VFO Hero Card
                val vfoInteraction = remember { MutableInteractionSource() }
                val haptics = rememberHaptics()
                val vfoShape = RoundedCornerShape(22.dp)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .pressableSpring(vfoInteraction, pressedScale = 0.985f)
                        .clip(vfoShape)
                        .background(Brush.verticalGradient(listOf(cardTop, cardBottom)))
                        .border(BorderStroke(1.dp, Brush.verticalGradient(listOf(cardBorderTop, cardBorderBottom))), vfoShape)
                        .clickable(interactionSource = vfoInteraction, indication = ripple(bounded = true)) {
                            haptics.tick(); open("射频参数")
                        }
                        .semantics { stateDescription = when (activity) { RadioActivity.TRANSMIT -> "发射中"; RadioActivity.RECEIVE -> "接收中"; else -> "待机" } },
                ) {
                    Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Surface(color = bandPillFill, shape = RoundedCornerShape(8.dp)) {
                                Text(s.radio.value("band").ifBlank { "—" }, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = cardAccent, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
                            }
                            Surface(color = statePillFill, shape = RoundedCornerShape(8.dp)) {
                                Row(Modifier.padding(horizontal = 8.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                    if (active) {
                                        Box(Modifier.size(7.dp).background(Color.White.copy(alpha = if (activity == RadioActivity.RECEIVE) 1f else pulseAlpha), CircleShape))
                                    }
                                    Text(
                                        when (activity) {
                                            RadioActivity.TRANSMIT -> "发射中 TX"
                                            RadioActivity.RECEIVE -> "接收中 RX"
                                            else -> "待机 STANDBY"
                                        },
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        fontFamily = FontFamily.Monospace,
                                        color = statePillInk,
                                    )
                                }
                            }
                        }
                        PreviewFrequency("接收 RX", s.status.value("freq.rx"), cardInk, cardSecondary, primary = true)
                        PreviewFrequency("发射 TX", s.status.value("freq.tx"), cardInk, cardSecondary, primary = false)
                        OpticalFrequencyRuler(s.status.value("freq.rx"), needleTint, onActiveCard = active)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.weight(1f)) {
                                Text(when (s.status.value("freq.bw")) { "0" -> "12.5 kHz"; "1" -> "25 kHz"; else -> "带宽 —" }, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = cardSecondary)
                                Text("SQ ${s.status.value("freq.sq").ifBlank { "—" }}", fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = cardSecondary)
                                Text(when (s.status.value("freq.power")) { "0" -> "低功率"; "1" -> "高功率"; else -> "功率 —" }, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = cardSecondary)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text("编辑参数", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = cardAccent)
                                Icon(Icons.Outlined.NorthEast, null, tint = cardAccent, modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                }

                // RF Signal Level Meter Card (24-segment bar + dBm, directly below VFO Hero Card)
                RfLevelMeterCard(
                    signal = RadioUiRules.effectiveRfSignal(s.connected, s.activity, s.httpRfSignal),
                    transmitting = rawActivity == RadioActivity.TRANSMIT,
                )

                // Bento 2 Shortcut Liquid Glass Cards
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PreviewShortcut("WORK MODE", "工作模式", modes.firstOrNull { it.first == modeCode }?.second ?: "等待更新", modeDot, Modifier.weight(1f)) { open("网络语音") }
                    PreviewShortcut("CHANNELS", "快捷信道", "${s.channels.length()} 个已保存", blue, Modifier.weight(1f), channels)
                }
                if (s.error.isNotBlank()) Text(s.error, color = red, style = MaterialTheme.typography.bodySmall)
                if (s.maintenance) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("维护中 · 请等待完成", color = amber)
                    if (s.progress >= 0) LinearProgressIndicator(progress = { s.progress / 100f }, modifier = Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            PreviewPttDock(manager, p, s, pttDown)
        }
    }
}

@Composable private fun PreviewFrequency(label: String, value: String, tint: Color, labelTint: Color, primary: Boolean) {
    val large = LocalDensity.current.fontScale > 1.35f
    if (large) Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = labelTint)
        PreviewDigits(value, tint, primary)
    } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, color = labelTint, modifier = Modifier.padding(bottom = 5.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { PreviewDigits(value, tint, primary) }
    }
}

@Composable private fun PreviewDigits(value: String, tint: Color, primary: Boolean) {
    val formatted = RadioUiRules.displayFrequency(value)
    val reduced = LocalReducedMotion.current
    AnimatedContent(
        targetState = formatted,
        transitionSpec = {
            if (reduced) fadeIn(snap()) togetherWith fadeOut(snap())
            else fadeIn(tween(180)) togetherWith fadeOut(tween(120))
        },
        label = "vfoFreqText",
    ) { shown ->
        val dot = shown.indexOf('.')
        BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            val scale = LocalDensity.current.fontScale
            val maxInt = if (primary) 38f else 30f
            val fitSize = maxWidth.value / (7.6f * .58f) / scale
            val intSp = minOf(maxInt, fitSize).coerceAtLeast(22f)
            val decSp = (intSp * 0.52f).coerceAtLeast(13f)
            val unitSp = (intSp * 0.30f).coerceAtLeast(10.5f)
            val annotated = buildAnnotatedString {
                if (dot > 0) {
                    withStyle(SpanStyle(fontSize = intSp.sp, fontWeight = FontWeight.ExtraBold, fontFamily = FontFamily.SansSerif, letterSpacing = (-1.4).sp, color = tint)) {
                        append(shown.substring(0, dot))
                    }
                    withStyle(SpanStyle(fontSize = decSp.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, letterSpacing = (-0.4).sp, color = tint.copy(alpha = .88f))) {
                        append(shown.substring(dot))
                    }
                } else {
                    withStyle(SpanStyle(fontSize = intSp.sp, fontWeight = FontWeight.ExtraBold, fontFamily = FontFamily.SansSerif, color = tint)) {
                        append(shown)
                    }
                }
                withStyle(SpanStyle(fontSize = unitSp.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, color = tint.copy(alpha = .55f))) {
                    append(" MHz")
                }
            }
            Text(annotated, maxLines = 1, softWrap = false, style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"))
        }
    }
}

@Composable private fun OpticalFrequencyRuler(rxValue: String, needleTint: Color, onActiveCard: Boolean = false) {
    val reduced = LocalReducedMotion.current
    val hairline = if (onActiveCard) Color.White.copy(alpha = .35f) else MaterialTheme.colorScheme.outlineVariant
    val tickColor = if (onActiveCard) Color.White.copy(alpha = .55f) else MaterialTheme.colorScheme.outline.copy(alpha = .45f)
    val freq = rxValue.toDoubleOrNull()
    val targetFrac = if (freq != null && freq > 0.0) {
        val center = (freq * 20.0).roundToInt() / 20.0
        (0.5 + ((freq - center) / 0.025) * 0.44).coerceIn(0.06, 0.94).toFloat()
    } else 0.5f
    val needleFrac by animateFloatAsState(
        targetValue = targetFrac,
        animationSpec = if (reduced) snap() else spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow),
        label = "rulerNeedle",
    )
    Canvas(Modifier.fillMaxWidth().height(18.dp)) {
        val w = size.width; val h = size.height
        drawLine(hairline, Offset(0f, 0f), Offset(w, 0f), strokeWidth = 1.dp.toPx())
        drawLine(hairline, Offset(0f, h), Offset(w, h), strokeWidth = 1.dp.toPx())
        val ticks = 36
        for (i in 0..ticks) {
            val x = w * i / ticks
            val major = i % 6 == 0
            val th = if (major) 7.dp.toPx() else 4.dp.toPx()
            drawLine(tickColor, Offset(x, h - th), Offset(x, h), strokeWidth = if (major) 1.2.dp.toPx() else 0.8.dp.toPx())
        }
        val nx = w * needleFrac
        drawLine(needleTint, Offset(nx, 0f), Offset(nx, h), strokeWidth = 2.2.dp.toPx())
    }
}

@Composable private fun PreviewShortcut(eyebrow: String, title: String, value: String, dotTint: Color, modifier: Modifier, click: () -> Unit) {
    GlassSurface(onClick = click, shape = RoundedCornerShape(18.dp), modifier = modifier) {
        Column(Modifier.fillMaxWidth().heightIn(min = 74.dp).padding(horizontal = 13.dp, vertical = 10.dp), verticalArrangement = Arrangement.Center) {
            Text(eyebrow, fontSize = 9.5.sp, lineHeight = 12.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, letterSpacing = .8.sp, color = secondary)
            Spacer(Modifier.height(3.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(7.dp).background(dotTint, CircleShape))
                Text(title, fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            Text(value, fontSize = 11.5.sp, lineHeight = 16.sp, color = secondary, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
    }
}

@Composable private fun PreviewPttDock(manager: DeviceManager, p: DeviceProfile, s: SessionView, pttDown: (String) -> Unit) {
    val haptics = rememberHaptics()
    val reduced = LocalReducedMotion.current
    var pressed by remember(p.id) { mutableStateOf(false) }
    var elapsed by remember(p.id) { mutableLongStateOf(0) }
    val enabled = s.connected && s.listening && s.mine && !s.maintenance
    LaunchedEffect(s.ptt) {
        elapsed = 0
        if (s.ptt) {
            val start = SystemClock.elapsedRealtime()
            while (true) {
                elapsed = (SystemClock.elapsedRealtime() - start) / 1000
                delay(250)
            }
        }
    }
    DisposableEffect(p.id) { onDispose { manager.pttUp(p.id) } }
    val reason = when {
        !s.connected -> "先连接电台"
        s.maintenance -> "维护中"
        !s.listening -> "先开启收听"
        !s.mine -> if (s.control.optBoolean("held")) "控制权由其他端持有" else "正在取得控制权…"
        else -> s.pttReason.ifBlank { "松开即结束" }
    }
    val live = s.activity.live(s.live)
    val inRelay = RadioStateRules.mode(live, s.status) == 2
    val networkSummary = RadioStateRules.networkSummary(live, s.status).takeUnless { inRelay }
    val fill by animateColorAsState(if (s.ptt) red else if (pressed || s.pttPending) amber else if (enabled) blue else panel, label = "pttFill")
    val ink = if (s.ptt || pressed || s.pttPending || enabled) Color.White else secondary
    val pttScale by animateFloatAsState(
        targetValue = if (pressed && !reduced) 0.975f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "pttScale",
    )
    val pulseHalo = if (s.ptt && !reduced) {
        val inf = rememberInfiniteTransition(label = "pttPulse")
        inf.animateFloat(
            initialValue = 0.25f,
            targetValue = 0.78f,
            animationSpec = infiniteRepeatable(tween(780, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "pttRing",
        ).value
    } else 0f

    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(top = 4.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (inRelay) RelayStatusBanner(NetworkModes.relayStatus(s.status, live, s.connected))
        GlassSurface(
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(
                    value = s.listening,
                    enabled = s.connected && !s.maintenance,
                    role = Role.Switch,
                    onValueChange = { haptics.click(); manager.toggleListening(p.id) },
                )
                .semantics { contentDescription = "手机收听" },
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(horizontal = 15.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(shape = RoundedCornerShape(12.dp), color = if (s.listening) green.copy(alpha = .14f) else insetSurface, modifier = Modifier.size(38.dp)) {
                    Box(contentAlignment = Alignment.Center) { Icon(Icons.Outlined.Headphones, null, tint = if (s.listening) green else secondary, modifier = Modifier.size(19.dp)) }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    val overload = s.ptt && (s.boardTxClipped() || s.microphoneLevel.clipped > 0)
                    val meterLabel = if (s.boardTxClipped()) "手台输出过载" else if (s.microphoneLevel.clipped > 0) "麦克风过载" else "发话电平 · ${s.microphoneLevel.label}"
                    Text(
                        if (s.ptt) meterLabel else if (s.listening) "正在收听" else "收听关闭",
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        color = if (overload) red else if (s.listening) green else MaterialTheme.colorScheme.onSurface,
                    )
                    // Reuse the existing subtitle height: PTT never moves under the finger.
                    if (s.ptt) Row(Modifier.fillMaxWidth().height(19.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        BladeMicMeter(s.microphoneLevel.fraction, overload, Modifier.weight(1f).height(10.dp))
                        Text("+${s.microphoneLevel.gainDb} dB", fontSize = 11.5.sp, fontFamily = FontFamily.Monospace, color = secondary)
                    } else Text(if (s.listening) "声音在手机播放" else "轻点开始收听", fontSize = 12.5.sp, lineHeight = 19.sp, color = secondary)
                }
                LiquidSwitch(
                    checked = s.listening,
                    onCheckedChange = { manager.toggleListening(p.id) },
                    enabled = s.connected && !s.maintenance,
                    activeColor = green,
                )
            }
        }
        val pttShape = RoundedCornerShape(20.dp)
        val pttBorder = when {
            s.ptt -> BorderStroke(2.dp, Color.White.copy(alpha = 0.35f + 0.45f * pulseHalo))
            enabled -> BorderStroke(1.dp, Color.White.copy(alpha = 0.36f))
            else -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        }
        Surface(
            color = fill,
            shape = pttShape,
            border = pttBorder,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 84.dp)
                .scale(pttScale)
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = "按住发话，松开结束"
                    stateDescription = if (s.ptt) "发话中" else reason
                    if (!enabled) disabled()
                }
                .pointerInput(p.id, enabled) {
                    detectTapGestures(onPress = {
                        if (!enabled) return@detectTapGestures
                        pressed = true
                        haptics.heavy()
                        pttDown(p.id)
                        var releasedByUser = false
                        try {
                            releasedByUser = tryAwaitRelease()
                        } finally {
                            pressed = false
                            haptics.tick()
                            manager.pttUp(p.id, releasedByUser)
                        }
                    })
                },
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.weight(1f)) {
                    Surface(shape = RoundedCornerShape(12.dp), color = if (enabled || s.ptt) Color.Black.copy(alpha = .18f) else insetSurface, modifier = Modifier.size(40.dp)) {
                        Box(contentAlignment = Alignment.Center) { Icon(Icons.Outlined.Mic, null, tint = ink, modifier = Modifier.size(20.dp)) }
                    }
                    Column {
                        Text(
                            if (s.ptt && !pressed) "正在结束发话" else if (s.ptt) "发话中 · 松开结束" else if (pressed || s.pttPending) "正在申请发话" else if (enabled) "按住发话 · PTT" else reason,
                            fontSize = 17.5.sp,
                            lineHeight = 23.sp,
                            fontWeight = FontWeight.Bold,
                            color = ink,
                        )
                        Text(
                            if (s.ptt) "ON AIR" else networkSummary ?: if (enabled) "松开即结束" else if (!s.listening) "开启收听后可使用" else reason,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            color = ink.copy(alpha = .86f),
                        )
                    }
                }
                Surface(shape = RoundedCornerShape(9.dp), color = if (enabled || s.ptt) Color.Black.copy(alpha = .18f) else insetSurface) {
                    Text(
                        if (s.ptt) "${elapsed / 60}:${(elapsed % 60).toString().padStart(2, '0')}" else if (enabled) "READY" else "LOCK",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = ink,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable private fun RfLevelMeterCard(signal: TimedRfSignal?, transmitting: Boolean) {
    val dark = LocalRadioDark.current
    val reduced = LocalReducedMotion.current
    var now by remember(signal, transmitting) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(signal, transmitting) {
        val expires = signal?.expiresAt() ?: return@LaunchedEffect
        delay((expires - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
        now = SystemClock.elapsedRealtime()
    }
    val reading = signal?.current(now)
    val rssi = reading?.rssi
    val fraction = RadioUiRules.rfMeterFraction(rssi, transmitting)
    val labelText = RadioUiRules.formatRfDbm(reading, transmitting)
    val count = 24
    val lit = (fraction * count).roundToInt().coerceIn(0, count)
    var peak by remember { mutableIntStateOf(0) }
    LaunchedEffect(lit, reduced, transmitting, reading != null) {
        if (transmitting || reading == null) {
            peak = 0
        } else if (reduced || lit >= peak) {
            peak = lit
        } else {
            delay(200)
            while (peak > lit) {
                peak = (peak - 1).coerceAtLeast(lit)
                delay(55)
            }
        }
    }
    val offColor = if (dark) Color.White.copy(alpha = 0.09f) else Color(0xFF0F172A).copy(alpha = 0.09f)
    val okColor = green
    val warnColor = amber
    val highColor = red
    val peakColor = if (dark) Color.White else blue
    val valueColor = when {
        transmitting -> highColor
        rssi != null && rssi >= 0 -> blue
        else -> secondary
    }
    GlassSurface(shape = RoundedCornerShape(16.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .semantics(mergeDescendants = true) {
                    contentDescription = if (rssi != null && !transmitting) {
                        "射频电平 $labelText，原始 RSSI $rssi"
                    } else "射频电平 $labelText"
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "RF LEVEL",
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 0.5.sp,
                color = secondary,
            )
            Canvas(Modifier.weight(1f).height(12.dp)) {
                val gap = 2.dp.toPx()
                val bw = ((size.width - gap * (count - 1)) / count).coerceAtLeast(1f)
                val peakIdx = if (!reduced && peak > lit && peak > 0) peak - 1 else -1
                val radius = CornerRadius(1.8.dp.toPx())
                for (i in 0 until count) {
                    val col = when {
                        i == peakIdx -> peakColor
                        i >= lit -> offColor
                        i < 15 -> okColor
                        i < 20 -> warnColor
                        else -> highColor
                    }
                    drawRoundRect(col, Offset(i * (bw + gap), 0f), Size(bw, size.height), radius)
                }
            }
            Text(
                labelText,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                color = valueColor,
                modifier = Modifier.widthIn(min = 58.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable private fun BladeMicMeter(fraction: Float, overload: Boolean, modifier: Modifier) {
    val offColor = MaterialTheme.colorScheme.outlineVariant
    val okColor = green
    val warnColor = blue
    val clipColor = red
    val peakColor = if (LocalRadioDark.current) Color.White else blue
    val count = 16
    val lit = (fraction.coerceIn(0f, 1f) * count).roundToInt()
    var peak by remember { mutableIntStateOf(0) }
    LaunchedEffect(lit) {
        if (lit >= peak) {
            peak = lit
        } else {
            delay(550)
            while (peak > lit) {
                peak = (peak - 1).coerceAtLeast(lit)
                delay(70)
            }
        }
    }
    Canvas(modifier) {
        val gap = 2.dp.toPx()
        val bw = (size.width - gap * (count - 1)) / count
        val peakIdx = if (peak > lit && peak > 0) peak - 1 else -1
        for (i in 0 until count) {
            val col = when {
                i == peakIdx -> peakColor
                i >= lit -> offColor
                overload || i >= 13 -> clipColor
                i >= 10 -> warnColor
                else -> okColor
            }
            drawRoundRect(col, Offset(i * (bw + gap), 0f), Size(bw, size.height), CornerRadius(2.dp.toPx()))
        }
    }
}
