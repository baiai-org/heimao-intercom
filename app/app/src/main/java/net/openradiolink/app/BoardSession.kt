package net.openradiolink.app

import android.content.Context
import android.net.Network
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class BoardSession(
    private val context: Context,
    initialProfile: DeviceProfile,
    network: Network?,
    private val update: (BoardSession,SessionView)->Unit,
    private val bind: suspend (DeviceProfile,String)->DeviceProfile,
    private val cache: suspend (DeviceProfile,JSONObject,Long)->Unit,
    private val microphoneType: (Boolean)->Unit,
    private val playbackType: (Boolean)->Unit,
    private val canRecord: ()->Boolean,
    private val trust: (BoardSession,CertificateFailure)->Unit,
    private val nameCache: suspend (DeviceProfile)->Unit = {},
):OwnedSession {
    var profile=initialProfile;private set
    val api=BoardApi(profile.endpoint(),network,PanelDomain.cachedIp(profile))
    val view=MutableStateFlow(SessionView(profileId=profile.id,phase="核对设备身份"))
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val client="android-"+UUID.randomUUID().toString().replace("-","")
    private val audioLock=Mutex();private val pttLock=Mutex()
    private val actions=Mutex()
    private val nameLock=Mutex()
    private val press=AtomicLong();private val reads=AtomicLong()
    @Volatile private var closed=false
    @Volatile private var audio: PcmAudio?=null
    @Volatile private var listeningWanted=false
    @Volatile private var sid=0L
    @Volatile private var tx=0L
    @Volatile private var heldTx=0L
    @Volatile private var pttMayBeActive=false
    private var lastRenew=0L
    @Volatile private var leaseWanted=false
    @Volatile private var takeoverArmed=true
    private var takeoverTries=0
    private var capabilities=JSONObject()
    private var setupHold=false
    private val realtime get()=capabilities.optInt("radio_activity")>=1
    fun currentView():SessionView=if(closed)view.value.copy(connected=false,
        phase=if(view.value.phase.startsWith("等待原手台"))view.value.phase else "正在关闭原手台连接") else view.value
    private fun publish(change: (SessionView)->SessionView) {
        view.update(change)
        update(this,currentView())
    }
    private fun acceptActivity(json:JSONObject) {
        if(closed)return
        val sample=RadioActivitySample.parse(json,api.deviceId) ?: return
        val now=SystemClock.elapsedRealtime()
        publish { old -> old.copy(activity=old.activity.accept(sample,now)) }
    }
    private fun SessionView.withHttpRfSignal(json: JSONObject, receivedAt: Long): SessionView {
        val sample = RfSignalSample.parse(json) ?: return this
        if ((httpRfSignal?.receivedAt ?: 0L) > receivedAt) return this
        return copy(httpRfSignal = TimedRfSignal(sample, receivedAt))
    }
    private suspend fun readActivity() { acceptActivity(api.activity()) }
    private fun liveNow()=view.value.activity.live(view.value.live)
    fun perform(action: suspend BoardSession.()->Unit): Job=scope.launch {
        if (closed) return@launch
        try { actions.withLock { if (!closed) action() } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { report(e) }
    }
    private fun report(e: Throwable) {
        if (closed) return
        if (e is CertificateFailure) trust(this,e)
        if (e is ApiFailure && e.status==423) {
            api.token="";listeningWanted=false;cancelPress();takeoverArmed=true
            /* 423: another client holds the lease; the read-only notice below
             * is the one the operator should keep, so no extra error here. */
            scope.launch { runCatching { stopListening(announce=false) } }
            /* 423 means another client holds the lease: go read-only and let the
             * operator decide; nothing is re-acquired silently. */
            publish { it.copy(mine=false,error="控制权已被其它入口取得，已转为只读") }
        } else if(e is PttDenied)publish{it.copy(error=e.message ?: "发话被阻止",pttNotice=e.message ?: "发话被阻止",pttNoticeId=SystemClock.elapsedRealtimeNanos())}
        else publish { it.copy(error=e.message ?: "连接失败") }
    }
    override suspend fun connect() {
        leaseWanted=false;takeoverArmed=true;takeoverTries=0
        verifyIdentity()
        if(profile.endpoint().mode=="SETUP" && capabilities.optInt("setup_session")>=1) {
            renewSetup()
            scope.launch {
                while(isActive && !closed) {
                    delay(15_000)
                    try { renewSetup() }
                    catch(e:CancellationException){throw e}
                    catch(e:Exception){report(e)}
                }
            }
        }
        if(realtime)readActivity()
        refresh(true)
        // Control stays with whoever the operator chooses; no silent acquisition.
        if(realtime)scope.launch {
            while(isActive && !closed) {
                val started=SystemClock.elapsedRealtime()
                if(!view.value.maintenance) {
                    val wsAt=audio?.lastActivityAt ?: 0L
                    if(wsAt==0L || started-wsAt>1500) {
                        try { withTimeout(2000){readActivity()} }
                        catch(e:TimeoutCancellationException){ /* bounded, single-flight fallback */ }
                        catch(e:CancellationException){throw e}
                        catch(e:Exception){if(e is CertificateFailure)report(e)}
                    }
                }
                val period=if(canRecord())200L else 3000L
                delay((period-(SystemClock.elapsedRealtime()-started)).coerceAtLeast(20L))
            }
        }
        scope.launch {
            var lastFull=SystemClock.elapsedRealtime()
            while (isActive && !closed) {
                delay(if(canRecord())1000 else 3000)
                if (view.value.maintenance) continue
                try {
                    if (!view.value.connected) verifyIdentity()
                    if(SystemClock.elapsedRealtime()-lastFull>=3000 || !view.value.connected){refresh(false);lastFull=SystemClock.elapsedRealtime()}
                    else if(!realtime)refreshActivity()
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    cancelPress();report(e)
                    publish { it.copy(connected=false,phase=if(e is IllegalArgumentException)"设备身份核对失败" else "等待当前设备恢复",ptt=false,pttPending=false) }
                    if(e is IllegalArgumentException) {
                        api.token="";runCatching { stopListening() };api.close();break
                    }
                }
            }
        }
        // One beat for the lease: renew while owned, otherwise keep trying to take
        // it back silently (a free board, or a web page that went idle).
        scope.launch {
            while (isActive && !closed) {
                delay(5000)
                if (view.value.maintenance) continue
                if (api.token.isNotBlank() && view.value.mine) {
                    try { applyControl(api.json("api/control",JSONObject().put("op","renew")));lastRenew=SystemClock.elapsedRealtime() }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        api.token="";listeningWanted=false;cancelPress();takeoverArmed=true
                        publish { it.copy(mine=false) }
                        scope.launch { runCatching { stopListening() } }
                        report(e)
                    }
                }
            }
        }
    }
    private suspend fun verifyIdentity() {
        val info=api.json("api/device")
        require(info.optInt("api_version")==2) { "手台需要升级到配套 Wi-Fi App 固件" }
        val id=info.optString("device_id")
        require(id.isNotBlank() && id.length<=64) { "设备身份无效" }
        require(profile.deviceId.isBlank() || profile.deviceId==id) { "这个地址返回了另一块手台，已停止连接" }
        require(api.deviceId.isBlank() || api.deviceId==id) { "设备身份发生变化，请核对访问入口" }
        api.deviceId=id;capabilities=info.optJSONObject("capabilities") ?: JSONObject()
        profile=bind(profile,id)
        if(capabilities.optInt("custom_name")>=1)acceptName(info,true)
        else if(profile.nameRevision>=0) { profile=profile.copy(customName="",nameRevision=-1);nameCache(profile) }
        publish { it.copy(profileId=profile.id,deviceId=id,phase="读取实际状态",error="",
            eqPresetsSupported=capabilities.optInt("eq_presets")>=1,
            customPortsSupported=capabilities.optInt("custom_ports")>=1,
            txTimeoutSupported=capabilities.optInt("tx_timeout")>=1) }
    }
    private suspend fun acceptName(data:JSONObject,verified:Boolean=false)=nameLock.withLock {
        if(closed || data.optString("device_id")!=api.deviceId || !data.has("custom_name") || !data.has("name_revision"))return@withLock
        val name=HandsetName.normalized(data.getString("custom_name"))
        val revision=data.getLong("name_revision")
        require(revision in 0..4294967295L) { "手台名称版本无效" }
        if(!verified && revision<profile.nameRevision)return@withLock
        if(profile.customName!=name || profile.nameRevision!=revision) {
            profile=profile.copy(customName=name,nameRevision=revision)
            nameCache(profile)
        }
    }
    suspend fun renameHandset(input:String,expected:Long) {
        val name=HandsetName.normalized(input)
        check(capabilities.optInt("custom_name")>=1) { "升级手台固件后可同步名称" }
        ensureLease();reads.incrementAndGet()
        try {
            val reply=api.json("api/device/name",JSONObject().put("custom_name",name).put("name_revision",expected))
            check(reply.optString("device_id")==api.deviceId && reply.getString("custom_name")==name) { "手台名称回读不一致" }
            acceptName(reply);refresh()
        } catch(e:ApiFailure) {
            if(e.status==409) { refresh();throw IOException("名称已变化或存储不可用，请核对最新名称后重试") }
            throw e
        }
    }
    suspend fun savePorts(http:Int,https:Int,p2p:Int):PortApplyResult {
        check(capabilities.optInt("custom_ports")>=1) { "升级手台固件后可自定义服务端口" }
        ensureLease();reads.incrementAndGet()
        val reply=api.json("api/ports",JSONObject().put("http",http).put("https",https).put("p2p",p2p))
        val result=PortRules.fromReply(reply)
        if(!result.restarting)refresh(true)
        return result
    }
    suspend fun resetPorts():PortApplyResult {
        check(capabilities.optInt("custom_ports")>=1) { "升级手台固件后可自定义服务端口" }
        ensureLease();reads.incrementAndGet()
        val reply=api.json("api/ports",JSONObject().put("reset",true))
        val result=PortRules.fromReply(reply)
        if(!result.restarting)refresh(true)
        return result
    }
    private suspend fun renewSetup() {
        api.setupSession("android-${profile.id}")
        setupHold=true
    }
    private fun applyControl(control: JSONObject) {
        val wasOwned=false
        val mine=true   /* no lease: a connected session may always act */
        control.remove("token")
        publish { it.copy(control=control,mine=mine) }
        if (wasOwned && !mine) {
            api.token="";listeningWanted=false;cancelPress()
            scope.launch { runCatching { stopListening() } }
        }
    }
    suspend fun refresh(tables: Boolean=false) {
        val version=reads.get()
        val status=api.json("api/status")
        val statusAt = SystemClock.elapsedRealtime()
        if(closed || version!=reads.get())return
        require(status.optString("device_id", api.deviceId) == api.deviceId) { "设备身份已变化，请重新连接" }
        acceptName(status)
        // Publish the status now; configuration queries do not hold up activity.
        publish {
            if (version != reads.get()) it else it.copy(
                status=status,connected=true,phase="已连接",updated=System.currentTimeMillis(),error="",
            ).withHttpRfSignal(status, statusAt)
        }
        val live=api.json("api/live")
        val liveAt = SystemClock.elapsedRealtime()
        val radio = try { api.json("api/radio") }
        catch (e: CancellationException) { throw e }
        catch (e: CertificateFailure) { throw e }
        catch (_: Exception) { null }
        require((radio?.optString("device_id", api.deviceId) ?: api.deviceId) == api.deviceId) { "设备身份已变化，请重新连接" }
        val wifi=api.json("api/wifi")
        val control=api.json("api/control")
        val deviceMaintenance=if(capabilities.optInt("maintenance")>=1) {
            try { api.json("api/maintenance") }
            catch(e:CancellationException){throw e}
            catch(e:Exception){JSONObject().put("available",false).put("err",e.message ?: "维护状态读取失败")}
        } else JSONObject()
        val channels=if (tables) JSONArray(String(api.bytes("api/channels",256*1024),Charsets.UTF_8)) else view.value.channels
        if (closed || version!=reads.get()) return
        applyControl(control)
        publish { old ->
            if (version != reads.get()) old else {
                val timeout = radio?.let(RadioUiRules::txTimeoutSeconds)
                val updated = old.copy(status=status,live=live,wifi=wifi,channels=channels,deviceMaintenance=deviceMaintenance,
                    connected=true,phase="已连接",updated=System.currentTimeMillis(),error="")
                    .withHttpRfSignal(live, liveAt)
                if (old.txTimeoutSaving) updated else updated.copy(radio=radio ?: old.radio,
                    txTimeoutReadFailed=old.txTimeoutSupported == true && timeout == null,
                    txTimeoutResult=if (timeout != null && timeout != RadioUiRules.txTimeoutSeconds(old.radio)) "" else old.txTimeoutResult)
            }
        }
    }
    private suspend fun refreshActivity() {
        val version=reads.get()
        val status=api.json("api/status")
        val statusAt = SystemClock.elapsedRealtime()
        val live=api.json("api/live")
        val liveAt = SystemClock.elapsedRealtime()
        if(closed || version!=reads.get())return
        acceptName(status)
        publish {
            if (version != reads.get()) it else it.copy(status=status,live=live,updated=System.currentTimeMillis())
                .withHttpRfSignal(status, statusAt).withHttpRfSignal(live, liveAt)
        }
    }
    suspend fun claim(takeover: Boolean=false, hold: Boolean=true) {
        check(!closed && view.value.connected)
        leaseWanted=true
        val result=try {
            api.claim(client,takeover,hold)
        } catch (e: ApiFailure) {
            if (e.status==409 && !takeover) throw ControlHeld(ControlRules.holder(view.value.control))
            throw e
        }
        val token=result.optString("token");require(token.length==64) { "手台没有签发控制凭据" }
        api.token=token;lastRenew=SystemClock.elapsedRealtime();applyControl(result)
        takeoverArmed=false;takeoverTries=0
    }
    /* The board has no control lease any more: one operator uses it, and the lease
     * only produced refusals (a page left open, a phone that reconnected). */
    private suspend fun ensureLease() {
        check(!closed && view.value.connected) { "当前手台尚未连接" }
    }
    private suspend fun radioIdle(): Boolean = try { ControlRules.idle(api.json("api/status")) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { false }
    suspend fun claimIfNeeded()=ensureLease()
    suspend fun release() {
        leaseWanted=false;takeoverArmed=false
        stopListening()
        if (api.token.isNotBlank()) api.json("api/control",JSONObject().put("op","release"))
        api.token="";publish { it.copy(mine=false) };refresh()
    }
    internal suspend fun deniedPeers():List<DeniedPeer> = parseDeniedPeers(api.json("api/np2p/denied"))
    internal suspend fun renamePeer(id:String,name:String,revision:Long) {
        ensureLease(); check(id.isNotBlank()) { "对端身份不可用，请刷新" }
        api.json("api/np2p/peer",JSONObject().put("op","rename").put("id",id)
            .put("name",HandsetName.normalized(name)).put("revision",revision));refresh()
    }
    internal suspend fun addNamedPeer(name:String,address:String,restore:Boolean,revision:Long) {
        ensureLease()
        api.json("api/np2p/peer",JSONObject().put("op","add").put("name",HandsetName.normalized(name))
            .put("address",address.trim()).put("restore",restore).put("revision",revision));refresh()
    }
    internal suspend fun saveDeviceMaintenance(cleanup:Boolean,restart:Boolean,revision:Long,value:Int,days:Int?) {
        ensureLease()
        val body=JSONObject().put("op","set").put("revision",revision)
            .put("cleanup_enabled",cleanup).put("restart_enabled",restart)
        if(days==null) body.put("restart_hours",value)
        else body.put("restart_days",days).put("restart_minute",value)
        val data=api.json("api/maintenance",body)
        publish{it.copy(deviceMaintenance=data)}
    }
    internal suspend fun cleanDeviceResources() {
        ensureLease();val data=api.json("api/maintenance",JSONObject().put("op","cleanup"))
        publish{it.copy(deviceMaintenance=data)}
    }
    internal suspend fun rebootDevice() {
        ensureLease()
        val before=api.json("api/maintenance");val boot=before.getString("boot_id")
        require(before.getString("device_id")==api.deviceId) { "设备身份变化，已停止操作" }
        reads.incrementAndGet();cancelPress()
        publish{it.copy(maintenance=true,phase="正在请求重启",taskResult="",error="")}
        try {
            stopPtt();stopListening(announce=false)
            api.json("api/maintenance",JSONObject().put("op","reboot").put("boot_id",boot))
            publish{it.copy(phase="等待手台重启",connected=false,mine=false)}
            withTimeout(60000) {
                while(true) {
                    delay(1500)
                    val data=try{api.json("api/maintenance")}catch(e:CancellationException){throw e}catch(_:Exception){continue}
                    require(data.optString("device_id")==api.deviceId) { "地址返回了另一台手台，已停止等待" }
                    if(data.optString("boot_id").isNotBlank() && data.optString("boot_id")!=boot) {
                        verifyIdentity();refresh();publish{it.copy(deviceMaintenance=data,taskResult="手台已重新上线，启动标识已更新")};break
                    }
                }
            }
        } catch(e:TimeoutCancellationException) {
            throw IOException("尚未确认重启完成，请检查连接；没有自动重发重启指令")
        } finally { publish{it.copy(maintenance=false)} }
    }
    suspend fun set(key: String,value: String) {
        ensureLease();reads.incrementAndGet()
        if(key=="ix_broker" && capabilities.optInt("network_endpoints")>=1) {
            api.json("api/network/broker",JSONObject().put("address",value))
            refresh()
            return
        }
        check(capabilities.optBoolean("json_settings")) { "需要支持新版参数接口的配套固件" }
        val response = api.json("api/set", JSONObject().put("k", key).put("v", value))
        when (key) {
            "spk_vol" -> {
                refresh()
                check(view.value.status.optInt("spk",-1)==value.toInt()) { "手台喇叭档位未确认" }
            }
            "rx_guard_p2p", "rx_guard_relay" -> {
                val mode = if (key == "rx_guard_p2p") 1 else 2
                val stored = response.optJSONObject("rx_guard_config")
                refresh()
                val confirmed = if (stored == null) RxGuardRules.read(view.value.status, mode)
                    else RxGuardRules.readConfig(stored).takeIf { stored.optInt("mode") == mode }
                check(confirmed != null && RxGuardRules.encode(confirmed) == value) {
                    "板端防回波保存值不一致，请刷新后重试"
                }
            }
            "bridge_echo_p2p", "bridge_echo_relay" -> {
                val mode = if (key == "bridge_echo_p2p") 1 else 2
                // A poll started before the acknowledgement can still carry the previous settings.
                val confirmedRead = reads.incrementAndGet()
                if (response.has("bridge_echo_config")) {
                    val confirmed = BridgeEchoRules.confirmed(response, null, mode)
                    check(confirmed != null && BridgeEchoRules.encode(confirmed) == value) {
                        "手台伪回波保存值不一致，请刷新后重试"
                    }
                    publish {
                        it.copy(status=BridgeEchoRules.withConfig(it.status, mode, confirmed))
                    }
                } else {
                    val status = api.json("api/status")
                    val statusAt = SystemClock.elapsedRealtime()
                    check(!closed && reads.get() == confirmedRead &&
                        status.optString("device_id", api.deviceId) == api.deviceId) {
                        "手台状态已变化，未能确认伪回波设置"
                    }
                    publish {
                        if (confirmedRead != reads.get()) it else it.copy(status=status)
                            .withHttpRfSignal(status, statusAt)
                    }
                    val confirmed = BridgeEchoRules.confirmed(response, status, mode)
                    check(confirmed != null && BridgeEchoRules.encode(confirmed) == value) {
                        "手台伪回波保存值不一致，请刷新后重试"
                    }
                }
            }
            "tail" -> check(acceptTail(response).id == value.toInt()) { "尾音类型回读不一致" }
            "tail_modes" -> check(acceptTail(response).modes == value.toInt()) { "尾音应用模式回读不一致" }
            "tail_gain_db" -> check(acceptTail(response).gainDb == value.toInt()) { "尾音音量回读不一致" }
            "tail_custom_del" -> {
                val confirmed = acceptTail(response)
                check(confirmed.id != 8 && confirmed.customSeconds == 0.0) { "尾音删除未确认" }
            }
            else -> refresh()
        }
    }

    suspend fun setTone(direction: String, value: String): String {
        require(direction == "rx" || direction == "tx")
        val key = "ctcss_$direction"
        set(key, value)
        val status = view.value.status
        check(status.value("freq.$key") == value) { "板端亚音保存值与本次设置不一致" }
        val radioConfig = status.optJSONObject("rf_config")
        val confirmation = radioConfig?.optInt("group_confirmation")
        val message = when (confirmation) {
            2 -> "模块参数回读一致，已保存"
            1 -> "模块应答并保存，参数未回读"
            else -> "板端已保存"
        }
        return if (direction == "rx" && status.value("freq.sq") == "0") "$message · 当前为 SQ 0 监听档"
            else message
    }

    private suspend fun txTimeoutRadio(): JSONObject {
        val radio = api.json("api/radio")
        val device = radio.optString("device_id").ifBlank { api.json("api/device").optString("device_id") }
        check(device == api.deviceId) { "设备身份已变化，请重新连接" }
        check(RadioUiRules.txTimeoutSeconds(radio) != null) { "发射超时回读无效" }
        return radio
    }

    suspend fun readTxTimeout() {
        reads.incrementAndGet()
        try {
            val radio = txTimeoutRadio()
            reads.incrementAndGet()
            publish { it.copy(radio=radio, txTimeoutReadFailed=false, txTimeoutResult="") }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            reads.incrementAndGet()
            publish { it.copy(txTimeoutReadFailed=true) }
            if (e is CertificateFailure) throw e
        }
    }

    suspend fun saveTxTimeout(seconds: Int): Boolean {
        reads.incrementAndGet()
        publish { it.copy(txTimeoutSaving=true, txTimeoutResult="") }
        try {
            ensureLease()
            val state = view.value
            check(seconds in 5..600 && state.txTimeoutSupported == true) { "发射超时设置不可用" }
            check(!state.maintenance) { "请结束维护后保存" }
            // Older firmware can return the value without an identity in /api/radio.
            if (state.radio.optString("device_id").isBlank()) {
                check(api.json("api/device").optString("device_id") == api.deviceId) { "设备身份已变化，请重新连接" }
            }
            try {
                api.json("api/set", JSONObject().put("k", "tx_timeout_s").put("v", seconds.toString()))
            } catch (e: CancellationException) { throw e }
            catch (e: CertificateFailure) { throw e }
            catch (e: ApiFailure) { if (e.status < 500) throw e }
            catch (_: Exception) { /* The write might have reached the device. Read once below. */ }
            val radio = txTimeoutRadio()
            val confirmed = RadioUiRules.txTimeoutSeconds(radio) == seconds
            publish { it.copy(radio=radio, txTimeoutReadFailed=false, txTimeoutResult=
                if (confirmed) "已保存，下一次发射生效" else "回读与输入不一致，请核对后重试") }
            return confirmed
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            publish { it.copy(txTimeoutResult=if (e is ApiFailure && e.status < 500) e.message.orEmpty()
                else "保存未确认，请核对后重试") }
            if (e is CertificateFailure) throw e
            return false
        } finally {
            reads.incrementAndGet()
            publish { it.copy(txTimeoutSaving=false) }
        }
    }

    private suspend fun acceptTail(response: JSONObject): TailSettings {
        val status = if (response.has("tail")) response else api.json("api/status")
        check(!closed && api.deviceId.isNotBlank() && status.optString("device_id") == api.deviceId) {
            "尾音响应的设备身份不匹配"
        }
        val confirmed = TailSettings.parse(status) ?: throw IOException("手台尾音状态未确认")
        reads.incrementAndGet()
        publish { it.copy(status = JSONObject(it.status.toString()).put("tail", status.getJSONObject("tail"))) }
        return confirmed
    }
    /**
     * One user action, six bands. The firmware's /api/set accepts a single band per
     * request, so this keeps the lock and the capability check once and refreshes
     * after the last write instead of after every band.
     */
    suspend fun setEq(direction: String,values: List<Int>) {
        require(direction=="spk" || direction=="mic") { "EQ 方向必须是 spk 或 mic" }
        require(EqPresets.valid(values)) { "EQ 需要 6 段，范围 −12～+6 dB" }
        ensureLease();reads.incrementAndGet()
        check(capabilities.optBoolean("json_settings")) { "需要支持新版参数接口的配套固件" }
        values.forEachIndexed { i,value ->
            api.json("api/set",JSONObject().put("k","eq_${direction}_${EqPresets.bands[i].key}").put("v",value.toString()))
        }
        refresh()
    }
    /** Firmware resets both directions at once, exactly like the web panel's "全部归 0 dB". */
    suspend fun resetEq() {
        ensureLease();reads.incrementAndGet()
        check(capabilities.optBoolean("json_settings")) { "需要支持新版参数接口的配套固件" }
        api.json("api/set",JSONObject().put("k","eq_reset").put("v","0"));refresh()
    }
    internal suspend fun readEqSlots(): EqSlots {
        check(capabilities.optInt("eq_presets")>=1) { "手台固件尚未提供 EQ 保存栏" }
        return EqSlots.parse(api.json("api/eq_presets"), api.deviceId)
    }

    internal suspend fun writeEqSlot(write: EqSlotWrite): EqSlots {
        check(api.deviceId == write.base.device) { "设备身份已变化，请重新连接" }
        check(capabilities.optInt("eq_presets")>=1) { "手台固件尚未提供 EQ 保存栏" }
        val body = write.body()
        ensureLease()
        if (write.op == EqSlotOp.APPLY) { reads.incrementAndGet() }
        val result = try {
            EqSlots.parse(api.json("api/eq_presets", body), api.deviceId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: CertificateFailure) {
            throw error
        } catch (error: Exception) {
            val latest = try {
                readEqSlots()
            } catch (retry: CancellationException) {
                throw retry
            } catch (retry: CertificateFailure) {
                throw retry
            } catch (_: Exception) {
                null
            }
            val conflict = error is ApiFailure && error.status==409
            if (conflict || latest==null || !write.confirmed(latest)) {
                throw EqSlotUnconfirmed(
                    if(conflict)"预设或当前 EQ 已变化，请核对后重试" else error.message ?: "EQ 写入未确认",
                    latest, error
                )
            }
            latest
        }
        if (!write.confirmed(result)) { throw EqSlotUnconfirmed("设备回读未确认，请核对后重试", result) }
        if (write.op == EqSlotOp.APPLY) {
            reads.incrementAndGet()
            publish { it.copy(status=result.active.putInto(JSONObject(it.status.toString()), "eq_")) }
        }
        return result
    }

    suspend fun channel(op: String,index: Int?=null,name: String="") {
        ensureLease();reads.incrementAndGet()
        val url=EndpointAddress.api(api.base,"api/channel").newBuilder().addQueryParameter("op",op)
        index?.let { url.addQueryParameter("i",it.toString()) }
        if (op=="save" || op=="edit") url.addQueryParameter("name",name)
        api.json("api/channel?"+url.build().encodedQuery);refresh(true)
    }
    suspend fun wifi(body: JSONObject):JSONObject {
        ensureLease();reads.incrementAndGet();val result=api.json("api/wifi",body);refresh();return result
    }
    suspend fun startListening()=audioLock.withLock {
        check(!closed)
        if (audio!=null) return@withLock
        ensureLease();listeningWanted=true
        val opened=api.json("api/sdr?on=1&client=${(SystemClock.elapsedRealtime()%4294967294L)+1}")
        sid=opened.getLong("sid");tx=opened.optLong("tx")
        val pipe=PcmAudio(context,api,sid,realtime,::acceptActivity,
            onLevel={ level -> if(!closed)publish{it.copy(microphoneLevel=level)} }) { problem ->
            if (!closed) {
                cancelPress();listeningWanted=false
                scope.launch { runCatching { stopListening() };report(problem) }
            }
        }
        audio=pipe
        try {
            playbackType(true);pipe.open()
            if (closed) throw CancellationException("device closed")
            publish { it.copy(listening=true,pttReason=pipe.transport,error="") }
        } catch (e: Exception) {
            withContext(NonCancellable) {
                pipe.close();audio=null;playbackType(false)
                runCatching { withTimeout(2000) { api.json("api/sdr?on=0&sid=$sid") } };sid=0
            }
            throw e
        }
    }
    /* Closes the board session and reports whether the close reached the
     * board.  A !ok reply from the board (已失效 / not enabled / close
     * timeout) already means the engine is off; the only real failure is a
     * close that never got there -- the one case that can leave a dead
     * listener behind -- and it is surfaced instead of swallowed. */
    suspend fun stopListening(announce: Boolean = true): Boolean {
        listeningWanted=false;stopPtt()
        return audioLock.withLock {
            val old=sid
            audio?.close();audio=null;playbackType(false)
            /* Nothing was open: the engine is already off. */
            var confirmed = old==0L
            var detail=""
            if (old!=0L) {
                val deadline=SystemClock.elapsedRealtime()+5000L
                var attempt=0
                while (!confirmed && SystemClock.elapsedRealtime()<deadline) {
                    var httpOk=false
                    var errorText:String?=null
                    try {
                        api.json("api/sdr?on=0&sid=$old" +
                            if (ReleaseConfirm.forceOnAttempt(attempt)) "&force=1" else "")
                        httpOk=true
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (e: Exception) {
                        errorText=e.message ?: e.javaClass.simpleName
                        detail="HTTP ${(e as? ApiFailure)?.status ?: "-"} $errorText"
                    }
                    /* The board's state is the authority; a lost reply or a
                     * close refused during the tail must not fail the upload
                     * when the engine is already down. */
                    val boardOn=if (httpOk) false else sdrOn()
                    confirmed=ReleaseConfirm.closed(httpOk,errorText,boardOn)
                    if (!confirmed && boardOn!=false) {
                        detail=if (detail.isEmpty()) "板端仍报告 sdr.on=true" else detail
                        ++attempt
                        delay(250)
                    }
                }
            }
            sid=0
            publish { s -> s.copy(listening=false,ptt=false,pttPending=false,
                error=if(announce && old!=0L && !confirmed && !closed)
                    "手台仍未停止收听（$detail）；请先松键，再重试上传"
                else s.error) }
            confirmed
        }
    }
    private suspend fun sdrOn():Boolean? = try {
        api.json("api/status").optJSONObject("sdr")?.optBoolean("on")
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { null }
    fun beginPress() {
        if (closed || !canRecord()) return
        /* One over at a time: a rapid second press while the previous OFF is
         * still in flight used to advance tx and then send an OFF the board
         * had never accepted, which could leave the carrier keyed. */
        if (heldTx!=0L || pttMayBeActive) return
        val ticket=press.incrementAndGet()
        perform {
            var t=0L
            var pipe:PcmAudio?=null
            var pending:PttAcknowledgments.Pending?=null
            var currentLive:JSONObject?=null
            var attemptMode:Int?=null
            try {
                pttLock.withLock {
                    check(audio!=null && view.value.listening) { "请先开启收听" }
                    ensureLease()
                    if (ticket!=press.get() || !canRecord()) return@withLock
                    val live=if(realtime) {
                        if(!view.value.activity.fresh(SystemClock.elapsedRealtime()) &&
                            withTimeoutOrNull(2000){readActivity();true}!=true)
                            throw IOException("未能及时获取手台状态，请检查连接后重试")
                        liveNow()
                    } else api.json("api/live")
                    if(ticket!=press.get() || !canRecord())return@withLock
                    currentLive=live;attemptMode=RadioStateRules.mode(live,view.value.status)
                    val liveAt = SystemClock.elapsedRealtime()
                    publish {
                        val updated = it.copy(live=live)
                        if (realtime) updated else updated.withHttpRfSignal(live, liveAt)
                    }
                    RadioStateRules.networkBlock(live,view.value.status)?.let{throw PttDenied(it)}
                    val next=tx+1;check(next<=4294967295L) { "请重新开启通联会话" };tx=next;t=tx
                    heldTx=t
                    pttMayBeActive=true
                    publish { it.copy(pttPending=true,error="") }
                    pipe=audio
                    microphoneType(true)
                    if (pipe!!.transport=="WebSocket") {
                        /* Fire the ON frame, start capture at once, and only
                         * wait for its ACK outside this lock: a blocked ACK
                         * must never delay the operator's release. */
                        pending=pipe.sendPtt(true,t)
                        pipe.startMicrophone(t)
                    } else {
                        val reply=pipe.ptt(true,t)
                        check(reply.optBoolean("ptt")) { "手台尚未进入发话状态" }
                        if (ticket!=press.get() || !canRecord()) return@perform
                        pipe.startMicrophone(t)
                    }
                }
                val request=pending
                if (request!=null) {
                    val reply=pipe!!.awaitPtt(request)
                    if (ticket!=press.get() || !canRecord()) return@perform
                    check(reply.optBoolean("ptt")) { "手台尚未进入发话状态" }
                    publish { it.copy(ptt=true,pttPending=false,pttReason="正在发话",audioSid=sid,audioTx=t) }
                } else if (t!=0L) {
                    publish { it.copy(ptt=true,pttPending=false,pttReason="正在发话",audioSid=sid,audioTx=t) }
                }
                if (t != 0L && capabilities.optInt("tx_timeout") >= 1) watchTransmitLimit(sid, t)
            } catch (e: Exception) {
                // A release that raced the ON reply already owns this ending.
                // Never abort its drain or send a second OFF from the ON waiter.
                if (t!=0L) {
                    pttLock.withLock {
                        if (ticket!=press.get() || heldTx!=t || audio!==pipe) return@perform
                        pipe?.finishMicrophone()
                        microphoneType(false)
                        if (e is PttRejected) {
                            heldTx = 0L
                            pttMayBeActive = false
                        }
                    }
                    if (e !is PttRejected) {
                        runCatching { withTimeout(3000) { api.json("api/sdr_ptt?on=0&sid=$sid&tx=$t&id=0") } }
                    }
                }
                publish { it.copy(ptt=false,pttPending=false) }
                if(e is PttRejected) {
                    var latest=currentLive ?: JSONObject()
                    if(e.reason=="network_not_ready") {
                        try {
                            if(realtime)withTimeoutOrNull(1000){readActivity();latest=liveNow()}
                            else withTimeoutOrNull(1000) { api.json("api/live") }?.let { live ->
                                latest = live
                                val receivedAt = SystemClock.elapsedRealtime()
                                publish { it.copy(live=live).withHttpRfSignal(live, receivedAt) }
                            }
                        }
                        catch(cancel:CancellationException){throw cancel}
                        catch(_:Exception){ }
                    }
                    val ready=latest.optBoolean("net_ready").takeIf{latest.has("net_ready")}
                    throw PttDenied(RadioStateRules.rejection(e.reason,RadioStateRules.mode(latest,view.value.status) ?: attemptMode,ready),e)
                }
                if (e is TimeoutCancellationException) throw IOException("发话应答超时",e)
                if (e !is CancellationException) throw e
            } finally {
                pending?.let { pipe?.discardPtt(it) }
            }
        }
    }
    private fun watchTransmitLimit(session: Long, transmission: Long) = scope.launch {
        while (!closed && sid == session && heldTx == transmission) {
            delay(500)
            val state = try {
                api.json("api/sdr_state?sid=$session")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                continue
            }
            if (state.optLong("sid") != session || state.optLong("tx") != transmission) continue
            if (state.optBoolean("ptt")) {
                val remaining = (state.optLong("remaining_ms") + 999) / 1000
                if (sid == session && heldTx == transmission) {
                    publish { it.copy(pttReason="发话剩余 ${remaining} 秒") }
                }
                continue
            }
            pttLock.withLock {
                if (sid == session && heldTx == transmission) {
                    press.incrementAndGet()
                    audio?.finishMicrophone()
                    microphoneType(false)
                    heldTx = 0L
                    pttMayBeActive = false
                    val reason = if (state.optString("reason") == "hold_limit") "已达发射超时" else "手台已结束本次发话"
                    publish { it.copy(ptt=false,pttPending=false,pttReason=reason,pttNotice=reason,
                        pttNoticeId=SystemClock.elapsedRealtimeNanos()) }
                }
            }
            break
        }
    }
    fun cancelPress(drain: Boolean=false) {
        val ticket=press.incrementAndGet()
        if (!drain) audio?.abortHttpSend()
        if (!closed) scope.launch { runCatching { stopPtt(drain,ticket) }.onFailure { report(it) } }
    }
    private suspend fun stopPtt(drain: Boolean=false, releaseTicket: Long?=null)=pttLock.withLock {
        if (releaseTicket!=null && releaseTicket!=press.get()) return@withLock
        val wasHeld=pttMayBeActive || view.value.ptt || view.value.pttPending
        /* The board appends its selected tail after the microphone stops. */
        val flushed=audio?.finishMicrophone(drain) ?: true
        microphoneType(false)
        if (wasHeld && sid!=0L && tx!=0L) {
            val s=sid; val t=if(heldTx!=0L) heldTx else tx
            var confirmed=false
            var detail=""
            runCatching {
                // Try the already-open WS first; HTTP below is the authority.
                val pipe=audio
                if(pipe?.transport=="WebSocket") {
                    val reply=withTimeoutOrNull(800){runCatching{pipe.ptt(false,t)}.getOrNull()}
                    if(reply!=null && !reply.optBoolean("ptt"))confirmed=true
                }
            }
            val deadline=SystemClock.elapsedRealtime()+2500L
            var attempt=0
            while(!confirmed && SystemClock.elapsedRealtime()<deadline) {
                runCatching {
                    val suffix=if(realtime)"&activity=1" else ""
                    val released=api.json("api/sdr_ptt?on=0&sid=$s&tx=$t&id=0$suffix")
                    released.optJSONObject("activity")?.let(::acceptActivity)
                    if(!released.optBoolean("ptt"))confirmed=true
                }.onFailure { e ->
                    detail="HTTP ${(e as? ApiFailure)?.status ?: "-"} ${e.message ?: e.javaClass.simpleName}"
                }
                if(!confirmed) {
                    val state=runCatching{api.json("api/sdr_state?sid=$s${if(realtime)"&activity=1" else ""}")}.getOrNull()
                    state?.optJSONObject("activity")?.let(::acceptActivity)
                    if(state?.optBoolean("ptt")==false)confirmed=true
                }
                ++attempt
                if(!confirmed && attempt%4==0) {
                    /* 800 ms without an accepted OFF: only force when the board
                     * still reports an actual PTT hold.  During tail (rel) the
                     * OFF was accepted; forcing there would cut the courtesy
                     * tone and recreate "carrier but no tail". */
                    val state=runCatching{api.json("api/sdr_state?sid=$s${if(realtime)"&activity=1" else ""}")}.getOrNull()
                    val holding=state?.optBoolean("ptt")==true
                    val releasing=state?.optBoolean("rel")==true || state?.optBoolean("tail")==true
                    val owner=state?.optString("owner").orEmpty()
                    val stuckOwner=owner.isNotBlank() && owner!="none" && !holding && !releasing
                    val matching = state != null && state.optLong("sid") == s && state.optLong("tx") == t
                    if(matching && !releasing && (holding || stuckOwner)) {
                        val forced=runCatching{api.json("api/sdr?on=0&sid=$s&force=1")}.isSuccess
                        if(forced){confirmed=true;audio?.close();audio=null;playbackType(false);sid=0}
                    }
                }
                if(!confirmed)delay(200)
            }
            if(!confirmed && !closed) {
                publish { it.copy(error=if(detail.isEmpty())"未能确认发射已停止" else "未能确认发射已停止（$detail）") }
            } else if(drain && !flushed && !closed) {
                publish { it.copy(error="网络未能在松键时发完最后一段语音") }
            }
            pttMayBeActive=false
        }
        heldTx=0L
        publish { it.copy(ptt=false,pttPending=false,listening=audio!=null,pttReason=audio?.transport ?: "") }
    }
    suspend fun upload(data: ByteArray,firmware: Boolean) {
        ensureLease()
        if (!stopListening()) throw IOException("收听未能在手台侧确认关闭，无法上传")
        reads.incrementAndGet()
        publish { it.copy(maintenance=true,progress=0,phase=if(firmware)"上传固件" else "上传尾音",error="") }
        try {
            api.json("api/control",JSONObject().put("op","renew"));lastRenew=SystemClock.elapsedRealtime()
            val activateTail = !firmware && capabilities.optInt("tail_activate") >= 1
            val path = when {
                firmware -> "api/ota"
                activateTail -> "api/tail_upload?activate=1"
                else -> "api/tail_upload"
            }
            var result=JSONObject()
            try { result=api.upload(path,data) { progress -> publish { it.copy(progress=progress) } } }
            catch(e: IOException) { if(e is ApiFailure || !firmware || view.value.progress<100)throw e }
            if (firmware) {
                api.token="";publish { it.copy(phase="等待重启并核对完整镜像",mine=false) }
                var verified=false
                repeat(40) {
                    if (!verified) {
                        delay(2000)
                        try {
                            verifyIdentity()
                            val running=api.bytes("api/firmware.bin")
                            verified=BoardApi.sha256(running)==BoardApi.sha256(data)
                        } catch (_: IOException) { }
                    }
                }
                check(verified) { "未能确认新固件运行，请核对设备后再试" }
            }
            val summary = if (firmware) {
                "完整运行镜像与所选文件一致。SHA256：${BoardApi.sha256(data)}"
            } else {
                val tail = if (activateTail) acceptTail(result) else {
                    set("tail", "8")
                    TailSettings.parse(view.value.status) ?: throw IOException("手台尾音状态未确认")
                }
                check(tail.id == 8 && tail.customPlayable) { "自定义尾音启用未确认" }
                if (tail.enabled) "已保存并启用自定义尾音，下一次发话生效"
                else "已保存并选用自定义尾音，当前模式未启用尾音"
            }
            publish { it.copy(phase=if(firmware)"升级校验完成" else "尾音上传完成",progress=100,
                taskResult=summary) }
        } finally {
            publish { it.copy(maintenance=false) }
            runCatching { refresh(true) }
        }
    }
    suspend fun exportFirmware(write: suspend (ByteArray)->Unit) {
        ensureLease();stopListening()
        publish { it.copy(maintenance=true,progress=-1,phase="下载运行固件",taskResult="") }
        try {
            val data=api.bytes("api/firmware.bin");write(data)
            publish { it.copy(taskResult="固件已保存。SHA256：${BoardApi.sha256(data)}") }
        } finally { publish { it.copy(maintenance=false,phase="已连接") } }
    }
    suspend fun diagnostic(op: String) {
        ensureLease();stopListening()
        api.json("api/speaker_diag?op=$op&ms=${if(op=="arm"||op=="replay")5000 else 3000}",JSONObject())
    }
    override suspend fun close() {
        if (closed) return
        closed=true;press.incrementAndGet();audio?.stopMicrophone()
        scope.cancel()
        withContext(NonCancellable) {
            try {
                stopPtt();stopListening()
                if (api.token.isNotBlank()) runCatching { withTimeout(2000) { api.json("api/control",JSONObject().put("op","release")) } }
                if (setupHold) runCatching { withTimeout(1000) {
                    api.setupSession("android-${profile.id}",release=true)
                } }
            } finally {
                api.token=""
                // TLS close_notify can write to the socket; selection is initiated on Main.
                withContext(Dispatchers.IO) { api.close() }
            }
            scope.coroutineContext[Job]?.join()
            if (view.value.updated>0) runCatching { cache(profile,view.value.status,view.value.updated) }
        }
    }
}
