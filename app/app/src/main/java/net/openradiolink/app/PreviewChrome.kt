package net.openradiolink.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.FormatListBulleted
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable internal fun PreviewHeader(choose: () -> Unit, info: () -> Unit, scrolled: Boolean = false) {
    val dark = LocalRadioDark.current
    val haptics = rememberHaptics()
    val barFill by animateColorAsState(
        targetValue = if (!scrolled) Color.Transparent else if (dark) Color(0xCC14161E) else Color(0xD9FFFFFF),
        animationSpec = tween(220),
        label = "headerGlass",
    )
    val lineColor by animateColorAsState(
        targetValue = if (!scrolled) Color.Transparent else if (dark) Color.White.copy(alpha = 0.12f) else Color(0xFF0F172A).copy(alpha = 0.08f),
        animationSpec = tween(220),
        label = "headerLine",
    )
    Column(Modifier.fillMaxWidth().background(barFill)) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 54.dp).padding(horizontal = 18.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val brandInteraction = remember { MutableInteractionSource() }
            Row(
                Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .pressableSpring(brandInteraction, pressedScale = 0.98f)
                    .clickable(interactionSource = brandInteraction, indication = null, onClick = { haptics.tick(); choose() })
                    .semantics { contentDescription = "选择手台" },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                GlassSurface(shape = RoundedCornerShape(11.dp), modifier = Modifier.size(36.dp)) {
                    Image(
                        painterResource(R.drawable.brand_portrait),
                        null,
                        Modifier.fillMaxSize().padding(2.dp).clip(RoundedCornerShape(9.dp)),
                        contentScale = ContentScale.Fit,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(Brand.APP, color = MaterialTheme.colorScheme.onSurface, fontSize = 16.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.2).sp)
                    Text(BuildConfig.VERSION_NAME, color = secondary, fontSize = 10.5.sp, lineHeight = 13.sp)
                }
            }
            GlassSurface(onClick = info, shape = CircleShape, elevated = true, modifier = Modifier.size(42.dp)) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.Info, "设备状态", tint = secondary, modifier = Modifier.size(18.dp))
                }
            }
        }
        HorizontalDivider(color = lineColor)
    }
}

@Composable internal fun PreviewNavigation(selected: Int, change: (Int) -> Unit) {
    val labels = listOf("通联", "信道", "设备", "更多")
    val icons = listOf(Icons.Outlined.Sensors, Icons.AutoMirrored.Outlined.FormatListBulleted, Icons.Outlined.Dashboard, Icons.Outlined.Tune)
    val dark = LocalRadioDark.current
    val reduced = LocalReducedMotion.current
    val haptics = rememberHaptics()

    Box(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        GlassSurface(shape = RoundedCornerShape(26.dp), elevated = true, modifier = Modifier.fillMaxWidth()) {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(5.dp)) {
                val itemW = maxWidth / labels.size
                val pillOffset by animateDpAsState(
                    targetValue = itemW * selected,
                    animationSpec = if (reduced) snap() else spring(dampingRatio = 0.74f, stiffness = Spring.StiffnessMediumLow),
                    label = "navPillSlide",
                )
                // Sliding Liquid Glass Highlight Capsule
                Box(
                    Modifier
                        .offset(x = pillOffset)
                        .width(itemW)
                        .height(54.dp)
                        .clip(RoundedCornerShape(21.dp))
                        .background(if (dark) blue.copy(alpha = 0.22f) else blue.copy(alpha = 0.13f))
                        .border(
                            1.dp,
                            if (dark) blue.copy(alpha = 0.42f) else blue.copy(alpha = 0.28f),
                            RoundedCornerShape(21.dp),
                        ),
                )
                Row(Modifier.fillMaxWidth()) {
                    labels.forEachIndexed { i, label ->
                        val on = selected == i
                        val interaction = remember { MutableInteractionSource() }
                        val tint by animateColorAsState(
                            targetValue = if (on) blue else secondary,
                            animationSpec = tween(180),
                            label = "navTint$i",
                        )
                        Column(
                            Modifier
                                .weight(1f)
                                .height(54.dp)
                                .clip(RoundedCornerShape(21.dp))
                                .pressableSpring(interaction, pressedScale = 0.94f)
                                .selectable(
                                    selected = on,
                                    interactionSource = interaction,
                                    indication = null,
                                    role = Role.Tab,
                                    onClick = { if (!on) haptics.tick(); change(i) },
                                ),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Icon(icons[i], null, tint = tint, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.height(2.dp))
                            Text(
                                label,
                                fontSize = 11.sp,
                                lineHeight = 14.sp,
                                fontWeight = if (on) FontWeight.Bold else FontWeight.Medium,
                                color = tint,
                            )
                        }
                    }
                }
            }
        }
    }
}
