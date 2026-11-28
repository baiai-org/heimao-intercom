@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class,androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package net.openradiolink.app

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/** Six bands, named exactly as the firmware's &#96;eq_&lt;dir&gt;_&lt;band&gt;&#96; keys. */
internal object EqPresets {
    data class Band(val key:String,val freq:String,val name:String)
    data class Preset(val id:String,val label:String,val values:List<Int>)

    val bands=listOf(
        Band("bass","150Hz","低音"),
        Band("warm","400Hz","暖度"),
        Band("body","900Hz","人声"),
        Band("clear","2.0k","清晰"),
        Band("pres","3.2k","临场"),
        Band("air","3.8k","空气"),
    )
    /** Identical to the web panel's four curves; +6 dB boost ceiling is the firmware's. */
    val presets=listOf(
        Preset("voice","人声清晰",listOf(-4,-4,0,3,2,2)),
        Preset("punch","穿透增强",listOf(-8,-8,0,5,5,3)),
        Preset("warm","温暖厚重",listOf(2,3,2,0,-3,-4)),
        Preset("flat","当前平直",listOf(0,0,0,0,0,0)),
    )
    /** 发射默认曲线：-12 是固件下限；接收仍从全 0 开始。 */
    val micDefault=listOf(0,0,0,0,0,0)
    const val MIN=-12
    const val MAX=6
    fun clamp(value:Int)=value.coerceIn(MIN,MAX)
    fun active(values:List<Int>):Preset?=presets.firstOrNull{it.values==values}
    fun label(value:Int)=if(value>0)"+$value" else "$value"
    fun valid(values:List<Int>)=values.size==bands.size&&values.all{it in MIN..MAX}
}

@Composable
internal fun Equalizer(manager:DeviceManager,p:DeviceProfile,s:SessionView) {
    var open by remember(p.id){mutableStateOf(false)}
    val spk=(0..5).joinToString("/"){s.status.value("eq_spk.$it").ifBlank{"—"}}
    val mic=(0..5).joinToString("/"){s.status.value("eq_mic.$it").ifBlank{"—"}}
    SettingRow("6 段均衡器","收 $spk · 发 $mic",enabled=s.connected&&!s.maintenance){manager.pttUp(p.id);open=true}
    if(open) {
        GlassModalBottomSheet(onDismissRequest={open=false}) {
            EqualizerSheet(manager,p,s)
        }
    }
}

@Composable
private fun EqualizerSheet(manager:DeviceManager,p:DeviceProfile,s:SessionView) {
    var direction by remember{mutableStateOf("spk")}
    val spk=remember{initialValues(s,"spk")}
    val mic=remember{initialValues(s,"mic")}
    var saving by remember{mutableStateOf(false)}
    var slotBusy by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf("")}
    val values=if(direction=="spk")spk else mic
    val enabled=s.connected&&!s.maintenance&&!saving&&!slotBusy

    fun run(done:String,block:suspend BoardSession.()->Unit) {
        if(saving||slotBusy)return
        saving=true;error=""
        manager.action(p.id){
            try {
                block()
                withContext(Dispatchers.Main){manager.message(done)}
            } catch(e:CancellationException){throw e}
            catch(e:Exception){withContext(Dispatchers.Main){error=e.message ?: "保存失败，请重试"};throw e}
            finally{withContext(Dispatchers.Main){saving=false}}
        }
    }

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal=20.dp).padding(bottom=24.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Text("均衡器",style=MaterialTheme.typography.headlineSmall,modifier=Modifier.weight(1f))
            Text(if(saving||slotBusy)"正在写入…" else "固定 EQ · −12 ～ +6 dB",color=secondary,style=MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            listOf("spk" to "接收 EQ（SPK）","mic" to "发话 EQ（MIC）").forEach{(key,label)->
                FilledTonalButton(onClick={direction=key},enabled=!saving,
                    colors=ButtonDefaults.filledTonalButtonColors(
                        containerColor=if(direction==key)MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant),
                    shape=RoundedCornerShape(14.dp),modifier=Modifier.weight(1f)){Text(label,style=MaterialTheme.typography.labelLarge)}
            }
        }
        EqCurve(values,Modifier.fillMaxWidth().height(110.dp))
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(2.dp)) {
            EqPresets.bands.forEachIndexed{i,band->
                Column(Modifier.weight(1f),horizontalAlignment=Alignment.CenterHorizontally) {
                    Text(EqPresets.label(values[i]),style=MaterialTheme.typography.labelMedium,
                        color=if(values[i]==0)secondary else MaterialTheme.colorScheme.primary)
                    VerticalFader(values[i],enabled,direction){values[i]=it}
                    Text(band.freq,style=MaterialTheme.typography.labelSmall,color=secondary,maxLines=1)
                    Text(band.name,style=MaterialTheme.typography.labelSmall,color=secondary,maxLines=1)
                }
            }
        }
        Text("拖动推子后点“保存这 6 段”；预设与“全部归 0”会立即写入手台。",color=secondary,style=MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            EqPresets.presets.forEach{preset->
                val on=EqPresets.active(values)==preset
                OutlinedButton(onClick={
                    for(i in 0..5)values[i]=preset.values[i]
                    run("已应用：${preset.label}"){setEq(direction,preset.values)}
                },enabled=enabled,shape=RoundedCornerShape(14.dp),
                    colors=if(on)ButtonDefaults.outlinedButtonColors(containerColor=MaterialTheme.colorScheme.primaryContainer) else ButtonDefaults.outlinedButtonColors()){
                    Text(preset.label)
                }
            }
        }
        if(error.isNotBlank())Text(error,color=red,style=MaterialTheme.typography.bodySmall)
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick={
                run("已全部归 0 dB"){
                    resetEq()
                    withContext(Dispatchers.Main){for(i in 0..5){spk[i]=0;mic[i]=0}}
                }
            },enabled=enabled,shape=RoundedCornerShape(17.dp),modifier=Modifier.weight(1f)){Text("全部归 0 dB")}
            Button(onClick={run("均衡器已保存"){setEq(direction,values.toList())}},enabled=enabled,
                shape=RoundedCornerShape(17.dp),modifier=Modifier.weight(1f)){Text(if(saving)"正在保存…" else "保存这 6 段")}
        }
        UserEqSlots(manager,p,s,enabled=!saving,
            curves={ EqCurves(spk.toList(),mic.toList()) },
            onApplied={ values ->
                for(i in 0..5){spk[i]=values.spk[i];mic[i]=values.mic[i]}
            },
            onBusy={ slotBusy=it })
    }
}

private fun initialValues(s:SessionView,direction:String)=
    (0..5).map{s.status.value("eq_${direction}.$it").toIntOrNull()?.let(EqPresets::clamp) ?: 0}.toMutableStateList()

@Composable
private fun EqCurve(values:List<Int>,modifier:Modifier) {
    val line=MaterialTheme.colorScheme.primary
    val grid=MaterialTheme.colorScheme.outlineVariant
    val bg=insetSurface
    val reduced=LocalReducedMotion.current
    val animSpec=if(reduced) snap<Float>() else spring(dampingRatio=0.78f,stiffness=Spring.StiffnessMediumLow)
    val v0 by animateFloatAsState(values[0].toFloat(),animSpec,label="eqC0")
    val v1 by animateFloatAsState(values[1].toFloat(),animSpec,label="eqC1")
    val v2 by animateFloatAsState(values[2].toFloat(),animSpec,label="eqC2")
    val v3 by animateFloatAsState(values[3].toFloat(),animSpec,label="eqC3")
    val v4 by animateFloatAsState(values[4].toFloat(),animSpec,label="eqC4")
    val v5 by animateFloatAsState(values[5].toFloat(),animSpec,label="eqC5")
    val animValues=listOf(v0,v1,v2,v3,v4,v5)
    Canvas(modifier.background(bg,RoundedCornerShape(16.dp))) {
        val w=size.width;val h=size.height
        val padX=16.dp.toPx(); val padY=12.dp.toPx()
        fun yOf(value:Float)=padY+(h-padY*2)*(EqPresets.MAX-value)/(EqPresets.MAX-EqPresets.MIN)
        listOf(EqPresets.MAX,0,-6,EqPresets.MIN).forEach{mark->
            val y=yOf(mark.toFloat())
            drawLine(grid,Offset(0f,y),Offset(w,y),strokeWidth=if(mark==0)1.8f else 1f)
        }
        val points=animValues.mapIndexed{i,v->Offset(padX+(w-padX*2)*i/5f,yOf(v))}
        val base=yOf(0f)
        val curve=Path().apply {
            moveTo(points.first().x,points.first().y)
            for(i in 0 until points.size-1) {
                val p0=points[maxOf(0,i-1)]
                val p1=points[i]
                val p2=points[i+1]
                val p3=points[minOf(points.lastIndex,i+2)]
                val c1x=p1.x+(p2.x-p0.x)/6f
                val c1y=(p1.y+(p2.y-p0.y)/6f).coerceIn(padY/2f,h-padY/2f)
                val c2x=p2.x-(p3.x-p1.x)/6f
                val c2y=(p2.y-(p3.y-p1.y)/6f).coerceIn(padY/2f,h-padY/2f)
                cubicTo(c1x,c1y,c2x,c2y,p2.x,p2.y)
            }
        }
        val fill=Path().apply {
            addPath(curve)
            lineTo(points.last().x,base)
            lineTo(points.first().x,base)
            close()
        }
        drawPath(fill,Brush.verticalGradient(listOf(line.copy(alpha=.30f),line.copy(alpha=.02f)),startY=0f,endY=h))
        drawPath(curve,line,style=androidx.compose.ui.graphics.drawscope.Stroke(width=2.8.dp.toPx(),cap=StrokeCap.Round))
        val dotHalf=3.8.dp.toPx()
        points.forEach{pt->
            drawCircle(Color.White,radius=dotHalf+1.2.dp.toPx(),center=pt)
            drawCircle(line,radius=dotHalf,center=pt)
        }
    }
}

@Composable
private fun VerticalFader(value:Int,enabled:Boolean,direction:String,changed:(Int)->Unit) {
    val dark=LocalRadioDark.current
    val reduced=LocalReducedMotion.current
    val haptics=rememberHaptics()
    val line=MaterialTheme.colorScheme.primary
    val track=if(dark)Color.White.copy(alpha=.14f) else Color(0xFF0F172A).copy(alpha=.12f)
    val zeroTick=MaterialTheme.colorScheme.outline
    var height by remember{mutableFloatStateOf(0f)}
    var dragging by remember(direction){mutableStateOf(false)}
    var lastVal by remember(direction){mutableIntStateOf(value)}
    fun valueAt(y:Float):Int {
        if(height<=0f)return value
        val ratio=(y/height).coerceIn(0f,1f)
        return EqPresets.clamp((EqPresets.MAX-ratio*(EqPresets.MAX-EqPresets.MIN)).roundToInt())
    }
    fun emit(next:Int) {
        if(next!=lastVal) {
            if(next==0 || next==EqPresets.MIN || next==EqPresets.MAX) haptics.click() else haptics.tick()
            lastVal=next
        }
        changed(next)
    }
    val animVal by animateFloatAsState(
        targetValue=value.toFloat(),
        animationSpec=if(dragging||reduced) snap() else spring(dampingRatio=0.78f,stiffness=Spring.StiffnessMediumLow),
        label="faderVal",
    )
    val trackW by animateDpAsState(
        targetValue=if(dragging&&enabled&&!reduced)7.dp else 4.5.dp,
        animationSpec=spring(dampingRatio=0.72f,stiffness=Spring.StiffnessMedium),
        label="faderTrackW",
    )
    val morph by animateFloatAsState(
        targetValue=if(dragging&&enabled&&!reduced)1f else 0f,
        animationSpec=spring(dampingRatio=Spring.DampingRatioMediumBouncy,stiffness=Spring.StiffnessMedium),
        label="faderMorph",
    )
    Box(Modifier.height(148.dp).width(42.dp)
        .onSizeChanged{height=it.height.toFloat()}
        .pointerInput(enabled,height,direction){
            if(!enabled)return@pointerInput
            detectTapGestures{offset->emit(valueAt(offset.y))}
        }
        .pointerInput(enabled,height,direction){
            if(!enabled)return@pointerInput
            detectDragGestures(
                onDragStart={offset->dragging=true;emit(valueAt(offset.y))},
                onDragEnd={dragging=false},
                onDragCancel={dragging=false},
                onDrag={change,_->change.consume();emit(valueAt(change.position.y))}
            )
        }) {
        Canvas(Modifier.fillMaxSize()) {
            val cx=size.width/2
            val tw=trackW.toPx()
            val zeroY=size.height*(EqPresets.MAX-0f)/(EqPresets.MAX-EqPresets.MIN)
            drawLine(zeroTick.copy(alpha=.45f),Offset(cx-11.dp.toPx(),zeroY),Offset(cx+11.dp.toPx(),zeroY),strokeWidth=1.2.dp.toPx())
            drawRoundRect(track,Offset(cx-tw/2f,0f),Size(tw,size.height),CornerRadius(tw/2f))
            val ty=size.height*(EqPresets.MAX-animVal)/(EqPresets.MAX-EqPresets.MIN)
            val fillCol=if(!enabled)track else if(animVal>=0f)line else line.copy(alpha=.62f)
            drawRoundRect(fillCol,Offset(cx-tw/2f,minOf(ty,zeroY)),Size(tw,abs(ty-zeroY)),CornerRadius(tw/2f))
            // Liquid Glass Fader Thumb
            val kw=20.dp.toPx()+5.dp.toPx()*morph
            val kh=13.dp.toPx()+4.dp.toPx()*morph
            val kCr=CornerRadius(kh/2f)
            if(morph>0.05f && enabled) {
                drawRoundRect(line.copy(alpha=.24f*morph),Offset(cx-kw/2f-3.dp.toPx(),ty-kh/2f-3.dp.toPx()),Size(kw+6.dp.toPx(),kh+6.dp.toPx()),CornerRadius((kh+6.dp.toPx())/2f))
            }
            val thumbAlpha=if(!enabled)0.55f else (0.98f-0.52f*morph)
            drawRoundRect(Color.White.copy(alpha=thumbAlpha),Offset(cx-kw/2f,ty-kh/2f),Size(kw,kh),kCr)
            val rimCol=if(morph>0.1f)Color.White.copy(alpha=.92f) else if(dark)Color.White.copy(alpha=.35f) else Color(0xFF0F172A).copy(alpha=.16f)
            drawRoundRect(rimCol,Offset(cx-kw/2f,ty-kh/2f),Size(kw,kh),kCr,style=androidx.compose.ui.graphics.drawscope.Stroke(width=(1.2f+0.6f*morph).dp.toPx()))
        }
    }
}
