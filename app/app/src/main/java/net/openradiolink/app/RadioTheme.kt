package net.openradiolink.app

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

internal val background:Color @Composable get()=MaterialTheme.colorScheme.background
internal val panel:Color @Composable get()=MaterialTheme.colorScheme.surface
internal val insetSurface:Color @Composable get()=if(LocalRadioDark.current)Color(0xFF090A0D) else Color(0xFFF1F2F6)
internal val secondary:Color @Composable get()=MaterialTheme.colorScheme.onSurfaceVariant
internal val blue:Color @Composable get()=MaterialTheme.colorScheme.primary
internal val green:Color @Composable get()=if(LocalRadioDark.current)Color(0xFF30D158) else Color(0xFF15803D)
internal val amber:Color @Composable get()=if(LocalRadioDark.current)Color(0xFFFFB340) else Color(0xFFB36200)
/* Mode accents, aligned with the web panel's mode palette (local green / P2P violet / relay orange-amber). */
internal val violet:Color @Composable get()=if(LocalRadioDark.current)Color(0xFFA78BFA) else Color(0xFF6441D9)
internal val red:Color @Composable get()=MaterialTheme.colorScheme.error
internal val LocalRadioDark=staticCompositionLocalOf{false}
internal val yesNo=listOf("0" to "关闭","1" to "开启")
internal val modes=listOf("0" to "本地电台","1" to "公网直连 P2P","2" to "网络中继 MQTT")

@Composable internal fun RadioTheme(appearance:String,reducedMotion:Boolean=false,content:@Composable ()->Unit) {
    val systemDark=isSystemInDarkTheme()
    val dark=when(appearance){"dark"->true;"system"->systemDark;else->false}
    // Apple Pro Silver Aluminum (default daylight) & Obsidian Titanium (night) + International Signal Orange.
    val scheme=if(dark)darkColorScheme(
        primary=Color(0xFFFF5A1F),onPrimary=Color.White,
        primaryContainer=Color(0xFF2D160E),onPrimaryContainer=Color(0xFFFF8659),
        secondaryContainer=Color(0xFF1B1D23),onSecondaryContainer=Color(0xFFF5F5F7),
        background=Color(0xFF050608),surface=Color(0xFF14161D),surfaceVariant=Color(0xFF22242B),
        surfaceContainerLowest=Color(0xFF050608),surfaceContainerLow=Color(0xFF14161D),surfaceContainer=Color(0xFF171A22),surfaceContainerHigh=Color(0xFF1E212B),surfaceContainerHighest=Color(0xFF262A36),
        onBackground=Color(0xFFF5F5F7),onSurface=Color(0xFFF5F5F7),onSurfaceVariant=Color(0xFF9A9DA8),
        outline=Color(0xFF686B75),outlineVariant=Color(0xFF272A34),error=Color(0xFFFF453A))
    else lightColorScheme(
        primary=Color(0xFFE84E1B),onPrimary=Color.White,
        primaryContainer=Color(0xFFFCEBE5),onPrimaryContainer=Color(0xFFD03F10),
        secondaryContainer=Color(0xFFF1F2F6),onSecondaryContainer=Color(0xFF1D1D1F),
        background=Color(0xFFF3F4F8),surface=Color.White,surfaceVariant=Color(0xFFEBECEF),
        surfaceContainerLowest=Color.White,surfaceContainerLow=Color.White,surfaceContainer=Color(0xFFF5F5F7),surfaceContainerHigh=Color(0xFFEEEFF3),surfaceContainerHighest=Color(0xFFE5E7EE),
        onBackground=Color(0xFF1D1D1F),onSurface=Color(0xFF1D1D1F),onSurfaceVariant=Color(0xFF6B6E77),
        outline=Color(0xFF8A8E99),outlineVariant=Color(0xFFE3E5EC),error=Color(0xFFD92620))
    val view=LocalView.current
    val activity=LocalActivity.current
    SideEffect { activity?.window?.let { window->WindowCompat.getInsetsController(window,view).apply {
        isAppearanceLightStatusBars=!dark;isAppearanceLightNavigationBars=!dark
    }
        // Android 7 cannot draw dark navigation icons. Keep its system bar dark in both themes.
        if(android.os.Build.VERSION.SDK_INT<26){
            @Suppress("DEPRECATION")
            window.navigationBarColor=0xFF121316.toInt()
        }
    } }
    CompositionLocalProvider(LocalRadioDark provides dark, LocalReducedMotion provides reducedMotion) {
        MaterialTheme(colorScheme=scheme,shapes=Shapes(small=RoundedCornerShape(10.dp),medium=RoundedCornerShape(14.dp),large=RoundedCornerShape(20.dp),extraLarge=RoundedCornerShape(26.dp)),typography=Typography(
            headlineLarge=MaterialTheme.typography.headlineLarge.copy(fontWeight=FontWeight.Bold),
            titleLarge=MaterialTheme.typography.titleLarge.copy(fontWeight=FontWeight.SemiBold),
            bodyLarge=MaterialTheme.typography.bodyLarge.copy(fontSize=15.5.sp,lineHeight=23.sp),
            bodyMedium=MaterialTheme.typography.bodyMedium.copy(fontSize=14.sp,lineHeight=21.sp),
            bodySmall=MaterialTheme.typography.bodySmall.copy(fontSize=12.5.sp,lineHeight=18.sp)
        ),content=content)
    }
}

@Composable internal fun Section(title:String,dense:Boolean=false,content:@Composable ColumnScope.()->Unit) {
    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text(title,style=MaterialTheme.typography.titleSmall,fontWeight=FontWeight.SemiBold,color=secondary,modifier=Modifier.padding(start=6.dp))
        GlassSurface(shape=RoundedCornerShape(20.dp)) {
            Column(Modifier.fillMaxWidth().padding(horizontal=15.dp,vertical=4.dp),verticalArrangement=Arrangement.spacedBy(if(dense)0.dp else 4.dp),content=content)
        }
    }
}

@Composable internal fun SettingRow(title:String,value:String="",subtitle:String="",enabled:Boolean=true,icon:ImageVector?=null,iconTint:Color?=null,click:()->Unit) {
    val largeText=LocalDensity.current.fontScale>1.3f
    val haptics=rememberHaptics()
    val interaction=remember{MutableInteractionSource()}
    Row(Modifier.fillMaxWidth().pressableSpring(interaction,enabled,0.985f)
        .clickable(interactionSource=interaction,indication=ripple(bounded=true),enabled=enabled,onClick={haptics.tick();click()})
        .heightIn(min=56.dp).padding(vertical=9.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        if(icon!=null) {
            val tint=iconTint ?: blue
            Surface(shape=RoundedCornerShape(10.dp),color=tint.copy(alpha=if(LocalRadioDark.current).18f else .11f),modifier=Modifier.size(34.dp)) {
                Box(contentAlignment=Alignment.Center){Icon(icon,null,tint=tint,modifier=Modifier.size(18.dp))}
            }
        }
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)) {
            Text(title,style=MaterialTheme.typography.bodyLarge,fontWeight=FontWeight.Medium)
            if(subtitle.isNotBlank())Text(subtitle,style=MaterialTheme.typography.bodySmall,color=secondary)
            if(largeText && value.isNotBlank())Text(value,style=MaterialTheme.typography.bodyMedium,color=secondary)
        }
        if(!largeText && value.isNotBlank())Text(value,style=MaterialTheme.typography.bodyMedium,color=secondary,modifier=Modifier.weight(.9f),textAlign=androidx.compose.ui.text.style.TextAlign.End)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight,null,tint=secondary,modifier=Modifier.size(18.dp))
    }
}
