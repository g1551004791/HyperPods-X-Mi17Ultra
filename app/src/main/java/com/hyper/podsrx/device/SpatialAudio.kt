package com.hyper.podsrx.device

import android.app.BroadcastOptions
import android.app.Service
import android.content.*
import android.media.*
import android.os.*
import com.hyper.podsrx.R
import com.hyper.podsrx.hook.BluetoothAudioWire
import com.hyper.podsrx.hook.DiagnosticLog
import com.hyper.podsrx.hook.PhonePlacementDetector
import com.hyper.podsrx.hook.PhoneReanchorGate
import com.hyper.podsrx.hook.SpatialWire
import com.hyper.podsrx.hook.StageOrigin
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.hyper.podsrx.i18n.Strings
import com.hyper.podsrx.i18n.UiText
import com.hyper.podsrx.i18n.stringResolver
import com.hyper.podsrx.i18n.text
import com.hyper.podsrx.protocol.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

enum class SpatialMode { OFF, FIXED, HEAD_TRACKING }

data class SpatialState(
    val capable:Boolean=false,val available:Boolean=false,val enabled:Boolean=false,
    val route:Boolean=false,val compatible:Boolean=false,val bridge:Boolean=false,
    val codec:String="",val rendering:Boolean=false,val headAvailable:Boolean=false,val nativeActive:Boolean=false,
    val status:String="",val motionActive:Boolean=false,val motionStatus:String="",
    val packets:Int=0,val poses:Int=0,val rate:Int=0,val vector:List<Double> = emptyList(),
    val calibrated:Boolean=false,val calibrationStep:Int=0,val collecting:Boolean=false,
    val testPlaying:Boolean=false,val testStatus:String=""
    ,val selfTesting:Boolean=false
    ,val acknowledgedService:Int=-1
    ,val acknowledgementError:Long=0,val sensorServices:String="",val ownershipStatus:String=""
    ,val trackingRequested:Boolean=false,val trackingStarting:Boolean=false,val stopping:Boolean=false
    ,val calibrationMode:Boolean=false,val calibrationPreparing:Boolean=false,val notice: UiText = text("")
    ,val modeChanging:Boolean=false,val requestedMode:SpatialMode?=null
    /** "Aim at phone": the stage origin is pinned to the phone's direction; moving the phone re-pins it. */
    ,val phoneAnchored:Boolean=false
    /** Remaining bleed-to-zero correction angle of a smooth re-anchor, degrees. */
    ,val phoneDelta:Double=0.0
    /** Phone-placement detector state: "rest" or "moving". */
    ,val placementState:String="rest"
    /** Why the stage was last re-pinned ("aim at phone on", "phone placed") and when. */
    ,val reanchorReason:String="",val reanchoredAt:Long=0L
    /** True while a placed phone is waiting for the head to turn and settle before re-pinning. */
    ,val reanchorArmed:Boolean=false
){
    val mode:SpatialMode? get()=when {
        !bridge -> null
        compatible&&nativeActive -> SpatialMode.HEAD_TRACKING
        compatible -> SpatialMode.FIXED
        else -> SpatialMode.OFF
    }
    val nativeModePending:Boolean get()=modeChanging||trackingStarting||stopping||calibrationMode||selfTesting

    fun diagnostic(strings: Strings)=JSONObject().put("capable",capable).put("available",available).put("enabled",enabled)
        .put("codec",codec).put("rendering",rendering).put("route",route).put("compatible",compatible).put("bridge",bridge)
        .put("headAvailable",headAvailable).put("nativeActive",nativeActive)
        .put("status",status.ifBlank { strings(R.string.waiting_system_spatial) }).put("motionActive",motionActive)
        .put("motionStatus",motionStatus.ifBlank { strings(R.string.motion_not_started) })
        .put("packets",packets).put("poses",poses).put("rate",rate).put("vector",vector.joinToString(","))
        .put("calibrated",calibrated).put("calibrationStep",calibrationStep).put("collecting",collecting)
        .put("testPlaying",testPlaying).put("testStatus",testStatus.ifBlank { strings(R.string.spatial_test_description) })
        .put("selfTesting",selfTesting)
        .put("acknowledgedService",acknowledgedService)
        .put("acknowledgementError",acknowledgementError).put("sensorServices",sensorServices)
        .put("ownershipStatus",ownershipStatus.ifBlank { strings(R.string.not_requested) })
        .put("trackingRequested",trackingRequested).put("trackingStarting",trackingStarting).put("stopping",stopping)
        .put("calibrationMode",calibrationMode).put("calibrationPreparing",calibrationPreparing).put("notice",notice.resolve(strings))
        .put("mode",mode?.name).put("modeChanging",modeChanging).put("requestedMode",requestedMode?.name)
        .put("phoneAnchored",phoneAnchored).put("phoneDelta",phoneDelta)
        .put("placement",placementState).put("reanchorReason",reanchorReason).put("reanchoredAt",reanchoredAt)
        .put("reanchorArmed",reanchorArmed)
}

/** Acquires and calibrates earbud motion, then forwards it to the Bluetooth renderer. */
class SpatialAudio(
    private val context: Service,
    private val write: (ByteArray) -> Boolean,
    private val restartControl: () -> Unit,
    private val usesNativeControl: () -> Boolean
) {
    private val strings = context.stringResolver()
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
    private val audio=context.getSystemService(AudioManager::class.java)
    private val audioHostReady = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothAudioWire.READY || sentFromUid == android.os.Process.BLUETOOTH_UID) refreshNow()
        }
    }
    private var observingAudioHost = false
    private val transactionMutex=Mutex()
    @Volatile private var remote:IBinder?=null
    private val owner=Binder()
    private val poseQueue=Channel<Pair<Long,List<Double>>>(Channel.CONFLATED)
    @Volatile private var profileService=16
    private var requestSequence=1024
    private val services=ConcurrentHashMap<Int,MotionCodec.SensorService>()
    @Volatile private var ownershipTouched=false
    private var ownershipBefore:Int?=null
    @Volatile private var finishing=false
    private var motionJob:Job?=null
    private var operationJob:Job?=null
    private var cleanupJob:Job?=null
    private var operation=0L
    @Volatile private var trackingRequested=false
    private var resumeTrackingAfterReadback = false
    /** Last mode the user picked in the app; HEAD_TRACKING is restored after any reconnect. */
    private val modePrefs=context.getSharedPreferences("spatial_mode",0)
    private val phoneAnchoredPref get()=modePrefs.getBoolean("phone_anchored",false)
    @Volatile private var forwardedAt=0L
    private var playbackJob:Job?=null
    private var session=0L
    @Volatile private var active=false
    @Volatile private var forwarding=false
    @Volatile private var selfTesting=false
    private var sequence=0L
    private var calibration=MotionCalibration()
    private var matrix:List<Double>?=null
    /** Stage origin: AOSP drift compensation plus Apple-style bleed-to-zero re-anchoring, shared with the hub. */
    private val stage=StageOrigin()
    /** "Aim at phone": the stage origin is pinned to the phone's direction. */
    @Volatile private var phoneAnchored=phoneAnchoredPref
    /** Watches the phone's linear acceleration while the app forwards poses with aim-at-phone on. */
    private val placement=PhonePlacementDetector()
    /** Holds a placed phone's re-anchor until the head has turned since and is still (a look at the phone). */
    private val gate=PhoneReanchorGate()
    private var observingPlacement=false
    private var placementSensorType=0
    private var placementMoving=false
    private val placementGravity=FloatArray(3)
    private val sensorManager get()=context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val placementSensor=object:SensorEventListener{
        override fun onSensorChanged(event:SensorEvent){
            if(!observingPlacement||event.sensor.type!=placementSensorType)return
            val v=event.values
            var ax=v[0].toDouble();var ay=v[1].toDouble();var az=v[2].toDouble()
            if(placementSensorType==Sensor.TYPE_ACCELEROMETER){
                // No linear-acceleration sensor: take gravity out with a low-pass.
                for(i in 0..2)placementGravity[i]+=0.2f*(v[i]-placementGravity[i])
                ax-=placementGravity[0];ay-=placementGravity[1];az-=placementGravity[2]
            }
            synchronized(this@SpatialAudio){
                val settled=placement.onAcceleration(event.timestamp/1_000_000.0,ax,ay,az)
                val moving=placement.moving()
                if(moving!=placementMoving){
                    placementMoving=moving
                    state{it.copy(placementState=if(moving)"moving" else "rest")}
                }
                // The phone is down, but the head is usually still turning away from it: arm
                // the re-anchor and let the pose stream fire it once the head settles too.
                if(settled&&forwarding&&phoneAnchored)gate.phonePlaced()
            }
        }
        override fun onAccuracyChanged(sensor:Sensor,accuracy:Int){/* magnitude only */}
    }
    private fun syncPlacement(){observePlacement(phoneAnchored&&forwarding)}
    private fun observePlacement(enabled:Boolean){
        if(enabled==observingPlacement)return
        try{
            val manager=sensorManager
            if(enabled){
                val m=manager?:return
                val linear=m.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
                val sensor=linear?:m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?:return
                placementSensorType=if(linear!=null)Sensor.TYPE_LINEAR_ACCELERATION else Sensor.TYPE_ACCELEROMETER
                placement.reset();placementGravity.fill(0f);placementMoving=false;gate.reset()
                m.registerListener(placementSensor,sensor,SensorManager.SENSOR_DELAY_UI,Handler(Looper.getMainLooper()))
                observingPlacement=true
            }else{
                manager?.unregisterListener(placementSensor)
                observingPlacement=false
                placement.reset();placementMoving=false;gate.reset()
                state{it.copy(placementState="rest",reanchorArmed=false)}
            }
        }catch(error:RuntimeException){DiagnosticLog.w("HyperPods-X","Phone placement sensor unavailable",error)}
    }
    /**
     * Smooth re-anchor after the phone was put down: the facing the head settled on after
     * turning becomes the phone's new direction and the old offset bleeds away. Called only once
     * the head has turned since the phone went down and is still now (see PhoneReanchorGate).
     */
    @Synchronized private fun reanchorStage(reason:String){
        if(!forwarding||!phoneAnchored)return
        val now=SystemClock.elapsedRealtime()
        stage.reanchor(now.toDouble())
        state{it.copy(phoneDelta=stage.pendingDegrees(),reanchorReason=reason,reanchoredAt=now,reanchorArmed=false)}
        DiagnosticLog.i("HyperPods-X","re-anchor (%s), bleeding %.1f deg".format(java.util.Locale.US,reason,stage.pendingDegrees()))
        DeviceRepository.saveDiagnostics()
    }
    private var latest:Quaternion?=null
    /** Newest computed stage vector and when it was captured; fed to the bridge at once on START. */
    private var lastPose:Pair<Long,List<Double>>?=null
    @Volatile private var latestAt=0L
    private var lastUi=0L
    private var rateAt=0L
    private var rateCount=0
    private var rawSaved=0
    @Volatile private var poses=0
    private var packets=0
    private val preferences=context.getSharedPreferences("spatial_calibration",0)
    private fun state(block:(SpatialState)->SpatialState){DeviceRepository.update{it.copy(spatial=block(it.spatial))}}

    fun start(){
        // Surface the persisted "aim at phone" choice and re-arm the hub: the hub may have
        // restarted since the toggle was set and needs the flag again.
        if (phoneAnchoredPref) {
            phoneAnchored=true
            state{it.copy(phoneAnchored=true)}
            scope.launch {
                delay(2500) // let the hub handshake land first
                PodsService.anchorToPhone(true)
            }
        }
        try {
            val audioChanges = IntentFilter(BluetoothAudioWire.READY).apply { addAction(BluetoothAudioWire.CHANGED) }
            context.registerReceiver(audioHostReady, audioChanges,
                android.Manifest.permission.BLUETOOTH_PRIVILEGED, null, Context.RECEIVER_EXPORTED)
            observingAudioHost = true
        } catch (error: RuntimeException) {
            DiagnosticLog.w("HyperPods-X", "Bluetooth audio host listener unavailable", error)
        }
        scope.launch {
            for((captured,vector)in poseQueue){
                if(!forwarding||SystemClock.elapsedRealtime()-captured>250)continue
                val generation=session
                val answer=request(SpatialWire.POSE,Bundle().apply{putLong("captured",captured);putLong("sequence",++sequence);putFloatArray("vector",vector.map{it.toFloat()}.toFloatArray())})
                synchronized(this@SpatialAudio){
                    if(forwarding&&session==generation&&!answer.getBoolean("ok"))stopMotion(text(R.string.tracking_interrupted))
                }
            }
        }
        scope.launch {
            while(isActive){
                refresh()
                // A visible page or a running session follows the host as it moves; otherwise the
                // route, the control channel and the pages ask for a refresh when it can change.
                if(following())withTimeoutOrNull(followMs){wake.receive()} else wake.receive()
            }
        }
        // A session started from a native panel, with no page open, is followed as well.
        scope.launch {
            DeviceRepository.state.map{it.spatial.let{s->s.calibrationMode||s.modeChanging||s.trackingRequested}}
                .distinctUntilChanged().collect{if(it)wake.trySend(Unit)}
        }
    }
    private val wake=Channel<Unit>(Channel.CONFLATED)
    private val followMs=1500L
    private fun following():Boolean {
        val s=DeviceRepository.state.value.spatial
        // A pending auto-resume follows the route too: without this the refresh loop dozes
        // while waiting for the system to hand the route back, and the resume never fires.
        return DeviceRepository.pagesVisible.value>0||active||forwarding||s.calibrationMode||s.modeChanging||s.trackingRequested
            ||(modePrefs.getBoolean("head_tracking",false)&&!forwarding)
    }
    private suspend fun bind():IBinder?=withContext(Dispatchers.Main){
        remote?.takeIf{it.isBinderAlive}?.let{return@withContext it}
        FrameworkBridge.publish()
        val deferred=CompletableDeferred<IBinder?>()
        val options = BroadcastOptions.makeBasic().apply { setShareIdentityEnabled(true) }
        context.sendOrderedBroadcast(Intent(SpatialWire.ACTION).setPackage(BluetoothAudioWire.HOST)
            .putExtra("created",SystemClock.elapsedRealtime()).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),null,options.toBundle(),
            object:BroadcastReceiver(){override fun onReceive(c:Context,i:Intent){
                val binder=if(resultCode==1)getResultExtras(false)?.getBinder("bridge")else null
                deferred.complete(binder)
            }},Handler(Looper.getMainLooper()),0,null,null)
        val binder=withTimeoutOrNull(1200){deferred.await()}
        remote=binder;binder
    }
    private suspend fun request(code:Int,extra:Bundle=Bundle(),address:String=DeviceRepository.state.value.address):Bundle=withContext(Dispatchers.IO){
        transactionMutex.withLock {
            try {
                repeat(2) { attempt ->
                    val binder=bind()?:return@withLock Bundle().apply{putString("status",strings(R.string.spatial_host_not_ready))}
                    val input=Parcel.obtain();val output=Parcel.obtain()
                    val answer=try {
                        input.writeInterfaceToken(SpatialWire.DESCRIPTOR)
                        extra.putString("address",address)
                        extra.putBinder("client",owner)
                        input.writeBundle(extra)
                        if(!binder.transact(code,input,output,0))error(strings(R.string.bridge_version_unsupported))
                        output.readException();output.readBundle(javaClass.classLoader)?:error(strings(R.string.bridge_empty_response))
                    }finally{input.recycle();output.recycle()}
                    // A completed retirement explicitly guarantees no command ran.
                    // Ordinary negative replies are not safe to retry automatically.
                    if(answer.getBoolean("bridgeRetired")){
                        if(remote===binder)remote=null
                        if(attempt==0)return@repeat
                    }
                    return@withLock answer
                }
                error(strings(R.string.spatial_bridge_reconnect_failed))
            }catch(error:CancellationException){throw error}
            catch(error:Exception){remote=null;Bundle().apply{putString("status",error.message?:error.javaClass.simpleName)}}
        }
    }
    fun refreshNow(){wake.trySend(Unit)}
    private suspend fun refresh(){
        val current=DeviceRepository.state.value
        if(current.address.isEmpty())return
        if(!active&&!current.spatial.calibrationMode&&current.model.isNotBlank()&&current.firmware.isNotBlank())loadCalibration()
        val queriedSession=session;val wasForwarding=forwarding
        val b=request(SpatialWire.QUERY,address=current.address)
        val bridgeReady=b.getBoolean("ok")
        val compatible=b.getBoolean("compatible")
        val tracking = b.getBoolean("nativeActive")
        val hasHead = b.getBoolean("headAvailable")
        synchronized(this){
            if(session!=queriedSession||forwarding!=wasForwarding||DeviceRepository.state.value.address!=current.address)return
            if (bridgeReady && !compatible &&
                (forwarding || trackingRequested && DeviceRepository.state.value.spatial.compatible)) {
                modePrefs.edit().putBoolean("head_tracking",false).apply()
                PodsService.refreshMotionConfig()
                stopMotion(text(R.string.system_spatial_disabled))
            } else if(forwarding&&!tracking){
                stopMotion(text(R.string.tracking_stopped_restart))
            }
            val available = b.getBoolean("available")
            val codec = b.getString(BluetoothAudioWire.QUERY).orEmpty()
            state{it.copy(capable=available,available=available,enabled=b.getBoolean("enabled"),
                codec=codec,rendering=b.getBoolean("rendering"),headAvailable=hasHead,
                route=b.getBoolean("route"),compatible=compatible,bridge=bridgeReady,nativeActive=forwarding&&tracking,
                status=if(forwarding&&tracking&&hasHead)strings(R.string.earbud_motion_connected)
                    else b.getString("status", if (bridgeReady) strings(R.string.spatial_dolby_ready) else strings(R.string.spatial_query_failed)))}
        }
        DeviceRepository.saveDiagnostics()
    }
    @Synchronized fun selectMode(mode:SpatialMode){
        resumeTrackingAfterReadback = false
        modePrefs.edit().putBoolean("head_tracking",mode==SpatialMode.HEAD_TRACKING).apply()
        // The hub reads the persisted choice to decide whether to take over after the app dies.
        FrameworkBridge.publish();PodsService.refreshMotionConfig()
        val device=DeviceRepository.state.value
        val current=device.spatial
        if(current.modeChanging||finishing||current.calibrationMode||selfTesting)return
        if(mode==SpatialMode.HEAD_TRACKING){startTracking();return}
        val canStop=mode==SpatialMode.OFF&&(active||trackingRequested||forwarding)
        if((!current.bridge||!current.route)&&!canStop){notice(text(R.string.wait_system_spatial_ready));return}
        if(current.mode==mode&&(mode==SpatialMode.OFF||current.enabled)&&!active&&!trackingRequested&&!forwarding)return
        if(active||trackingRequested||forwarding)stopMotion(text(R.string.switching_spatial_mode))
        val cleanup=cleanupJob
        state{it.copy(modeChanging=true,requestedMode=mode,notice=text(""))}
        scope.launch{
            try{
                // An in-flight START must finish cleanup before changing the device preference.
                cleanup?.join()
                ensureActive()
                val enabled=mode==SpatialMode.FIXED
                val answer=request(SpatialWire.FIXED,Bundle().apply{putBoolean("enabled",enabled)},address=device.address)
                check(answer.getBoolean("ok")){answer.getString("status",strings(R.string.spatial_mode_update_failed))}
                refresh()
                val reported=DeviceRepository.state.value.spatial
                check(reported.bridge&&reported.compatible==enabled&&!reported.nativeActive&&
                    (!enabled||reported.enabled)){strings(R.string.spatial_mode_unconfirmed)}
            }catch(error:CancellationException){throw error}
            catch(error:Exception){notice(error.message?.let(::text) ?:text(R.string.spatial_mode_update_failed));refresh()}
            finally{
                state{it.copy(modeChanging=false,requestedMode=null)}
                DeviceRepository.saveDiagnostics()
            }
        }
    }
    @Synchronized private fun loadCalibration(){
        if(DeviceRepository.state.value.spatial.calibrationMode)return
        val device=DeviceRepository.state.value
        // Model and firmware are only cross-checked once the session has reported them: an
        // auto-resume right after a cold start can run before the first identity report, and
        // the matrix is tied to the earbuds' physical fit, not to when the phone learned them.
        val savedAddress=preferences.getString("address","").orEmpty()
        val modelOk=device.model.isBlank()||preferences.getString("model","")==device.model
        val firmwareOk=device.firmware.isBlank()||preferences.getString("firmware","")==device.firmware
        matrix=if(savedAddress==device.address&&modelOk&&firmwareOk)
            preferences.getString("matrix",null)?.split(",")?.mapNotNull{it.toDoubleOrNull()}?.takeIf{it.size==9&&it.all{v->v.isFinite()}} else null
        state{it.copy(calibrated=matrix!=null,calibrationStep=if(matrix!=null)3 else calibration.progress)}
    }
    private fun notice(value: UiText){state{it.copy(notice=value)};DeviceRepository.saveDiagnostics()}
    private suspend fun prepareMotion(){
        check(DeviceRepository.state.value.connected){strings(R.string.connect_and_wear_both)}
        motion(true)
        withTimeout(25000){
            while(active&&SystemClock.elapsedRealtime()-latestAt>250)delay(50)
        }
        check(active&&latest!=null){strings(R.string.motion_unavailable)}
    }
    /** Head tracking owns discovery, the spatializer prerequisite and the real pose bridge. */
    @Synchronized private fun startTracking(){
        if(trackingRequested||finishing||DeviceRepository.state.value.spatial.modeChanging||DeviceRepository.state.value.spatial.calibrationMode)return
        loadCalibration()
        if(matrix==null){notice(text(R.string.calibrate_first));return}
        val device=DeviceRepository.state.value
        if(!device.connected){notice(text(R.string.connect_and_wear_both));return}
        if(!device.spatial.available){notice(text(R.string.spatial_dolby_unavailable));return}
        trackingRequested=true;val generation=++operation
        state{it.copy(trackingRequested=true,trackingStarting=true,requestedMode=SpatialMode.HEAD_TRACKING,notice=text(""))}
        operationJob=scope.launch{
            try{
                prepareMotion()
                val fixed=request(SpatialWire.FIXED,Bundle().apply{putBoolean("enabled",true)},address=device.address)
                check(fixed.getBoolean("ok")){strings(R.string.spatial_enable_failed)}
                ensureActive()
                synchronized(this@SpatialAudio){
                    check(operation==generation&&active&&trackingRequested)
                    // Start tracking from where the head is now: the next pose is the stage's
                    // origin (AOSP recenter() = reset the drift compensator). With aim-at-phone
                    // this is the same as pinning the phone to the present facing.
                    stage.recenter();gate.reset()
                }
                val result=request(SpatialWire.START,address=device.address)
                ensureActive()
                check(result.getBoolean("ok")){strings(R.string.tracking_enable_failed)}
                // The host's watchdog drops the session if no pose lands within 800ms of START,
                // and the sender only runs once forwarding is set. Nothing that can take time may
                // sit between those two steps: set the flag first, then do the bookkeeping.
                synchronized(this@SpatialAudio){
                    if(operation==generation&&active&&trackingRequested){
                        forwarding=true
                        // The session was just acknowledged but the earbuds may not report again
                        // for a while when the head is still, and the host drops a session that
                        // sees no pose within 800ms. Send the pose we already computed.
                        lastPose?.let{poseQueue.trySend(it)}
                    }
                }
                syncPlacement()
                state{it.copy(nativeActive=true,trackingStarting=false,requestedMode=null)}
                refresh()
            }catch(error:TimeoutCancellationException){
                synchronized(this@SpatialAudio){if(operation==generation)stopMotion(text(R.string.earbud_response_timeout))}
            }catch(error:CancellationException){throw error}
            catch(error:Exception){
                synchronized(this@SpatialAudio){if(operation==generation)stopMotion(error.message?.let(::text) ?:text(R.string.enable_failed_retry))}
            }
        }
    }
    @Synchronized fun beginCalibration(){
        resumeTrackingAfterReadback = false
        if(finishing||trackingRequested||forwarding||DeviceRepository.state.value.spatial.modeChanging||DeviceRepository.state.value.spatial.calibrationMode)return
        if(!DeviceRepository.state.value.connected){notice(text(R.string.connect_and_wear_both));return}
        calibration=MotionCalibration();val generation=++operation
        // Keep the last successful matrix until all three replacement steps pass.
        state{it.copy(calibrationMode=true,calibrationPreparing=true,calibrationStep=0,collecting=false,notice=text(""))}
        operationJob=scope.launch{
            try{
                prepareMotion()
                synchronized(this@SpatialAudio){if(operation==generation)state{it.copy(calibrationPreparing=false)}}
            }catch(error:TimeoutCancellationException){
                synchronized(this@SpatialAudio){if(operation==generation)stopMotion(text(R.string.earbud_response_timeout))}
            }catch(error:CancellationException){throw error}
            catch(error:Exception){
                synchronized(this@SpatialAudio){if(operation==generation)stopMotion(error.message?.let(::text) ?:text(R.string.calibration_prepare_failed))}
            }
        }
    }
    @Synchronized fun cancelCalibration(){
        if(!DeviceRepository.state.value.spatial.calibrationMode)return
        stopMotion(text(R.string.calibration_cancelled))
        calibration=MotionCalibration();loadCalibration()
    }
    @Synchronized fun motion(enabled:Boolean){
        if(!enabled){stopMotion(text(R.string.motion_stopped));return}
        if(active||selfTesting||finishing)return
        DeviceRepository.log(strings(R.string.motion_subscription_request, scope.isActive))
        if(!DeviceRepository.state.value.connected){DeviceRepository.message(R.string.connect_and_wear_both);return}
        DeviceRepository.update{it.copy(message="",messageCode=0,messageControl=null,messageText=text(""))}
        loadCalibration();active=true;session++;val generation=session
        stage.recenter();gate.reset();lastPose=null;latest=null;latestAt=0;poses=0;packets=0;rawSaved=0;rateAt=SystemClock.elapsedRealtime();rateCount=0;services.clear()
        File(context.filesDir,"motion-sample.bin").delete()
        state{it.copy(motionActive=true,motionStatus=strings(R.string.subscribing_motion),packets=0,poses=0,rate=0,vector=emptyList(),collecting=false,acknowledgedService=-1,acknowledgementError=0,sensorServices="",ownershipStatus=strings(R.string.not_requested))}
        motionJob=scope.launch {
            val route=request(SpatialWire.QUERY)
            if(!route.getBoolean("route")||audio.mode!=AudioManager.MODE_NORMAL){stopMotion(text(R.string.select_earbuds_and_end_call));return@launch}
            // The hub keeps the earbuds' motion subscription alive while it owns the stream
            // and relays every report here untouched. Re-running the RTBuddy handshake on a
            // live stream resets it (the host's watchdog drops a session that sees no pose
            // for 800ms), so if reports are already arriving keep them instead.
            val reused=withTimeoutOrNull(700){
                while(poses<2)delay(30)
                true
            }?:false
            if(reused){
                DeviceRepository.log(strings(R.string.motion_subscription_request, scope.isActive)+" · reuse")
            }else{
                for(setup in MotionCodec.rtBuddySetup()){
                    if(!active||session!=generation)return@launch
                    write(setup);delay(150)
                }
                delay(800)
                state{it.copy(motionStatus=strings(R.string.reading_sensor_services))}
                if(!write(MotionCodec.descriptorRequest(++requestSequence))){stopMotion(text(R.string.sensor_discovery_failed));return@launch}
                delay(2000)
                ownershipBefore=DeviceRepository.state.value.controls[6]?.firstOrNull()?.takeIf{it in 0..1}
                if (ownershipBefore != 1 && (ownershipBefore == 0 || !usesNativeControl())) {
                    state{it.copy(motionStatus=strings(R.string.requesting_control_session),ownershipStatus=strings(R.string.requesting))}
                    synchronized(this@SpatialAudio){
                        if(!active||session!=generation)return@launch
                        ownershipTouched=write(Aacp.control(6,listOf(1)))
                    }
                    delay(1200)
                    val owns=DeviceRepository.state.value.controls[6]?.firstOrNull()==1
                    state{it.copy(ownershipStatus=if(owns)strings(R.string.earbuds_confirmed)else strings(R.string.requested_unconfirmed))}
                    write(MotionCodec.descriptorRequest(++requestSequence));delay(1800)
                } else if (ownershipBefore == 1) state { it.copy(ownershipStatus = strings(R.string.control_session_owned)) }
                val discovered=services.values.filter{it.name.equals("devmotion6",true)}.map{it.id}
                val candidates=if(discovered.isNotEmpty())discovered else listOf(15,16,14,6)
                // First pass waits 4s per candidate; a failed pass retries quickly so an
                // auto-resume right after (re)connect does not sit on a stale candidate.
                for(round in 0..1){
                    for(candidate in candidates){
                        if(!active||session!=generation)return@launch
                        profileService=candidate
                        state{it.copy(motionStatus=strings(R.string.subscribing_motion_service, candidate),acknowledgedService=-1,acknowledgementError=0)}
                        if(!write(MotionCodec.subscription(candidate,20000,++requestSequence))){stopMotion(text(R.string.motion_subscription_failed));return@launch}
                        delay(if(round==0)4000L else 800L)
                        if(poses>0)break
                        write(MotionCodec.subscription(candidate,0,++requestSequence))
                    }
                    if(poses>0)break
                    if(round==0)state{it.copy(motionStatus=strings(R.string.resuming_head_tracking))}
                }
            }
            if(poses==0){stopMotion(text(R.string.quaternion_missing));return@launch}
            while(active&&session==generation){
                delay(1000)
                if(SystemClock.elapsedRealtime()-latestAt>2500){stopMotion(text(R.string.motion_stream_interrupted));return@launch}
                if(!forwarding&&SystemClock.elapsedRealtime()-rateAt>300000){stopMotion(text(R.string.motion_diagnostic_finished));return@launch}
            }
        }
    }
    @Synchronized private fun stopMotion(reason: UiText){
        if(finishing)return
        val pendingOperation=operationJob;operationJob=null;operation++
        pendingOperation?.cancel();trackingRequested=false
        if(active)write(MotionCodec.subscription(profileService,0,++requestSequence))
        val pendingMotion=motionJob
        active=false;forwarding=false;session++;motionJob?.cancel();motionJob=null
        syncPlacement()
        val restore=ownershipTouched;val previous=ownershipBefore
        ownershipTouched=false;ownershipBefore=null;finishing=true
        state{it.copy(motionActive=false,nativeActive=false,motionStatus=reason.resolve(strings),collecting=false,rate=0,
            trackingRequested=false,trackingStarting=false,requestedMode=null,stopping=true,calibrationMode=false,calibrationPreparing=false,notice=reason)}
        cleanupJob=scope.launch{
            try{
                // A cancelled START may already be inside Binder. Join it before STOP and
                // before allowing another user request to create a replacement tracker.
                pendingOperation?.join();pendingMotion?.join()
                while(poseQueue.tryReceive().isSuccess){}
                disableForwarding()
                if(restore&&DeviceRepository.state.value.connected){
                    if(previous==0)write(Aacp.control(6,listOf(0)))
                    else restartControl() // Unknown original session state: recreate the control channel.
                }
            }finally{synchronized(this@SpatialAudio){state{it.copy(ownershipStatus=strings(R.string.sampling_session_ended),stopping=false)};finishing=false}}
        }
        DeviceRepository.log(reason.resolve(strings));DeviceRepository.saveDiagnostics()
    }
    @Synchronized fun packet(packet:ByteArray){
        if(!active)return
        packets++
        if(packets<=8||SystemClock.elapsedRealtime()-lastUi>200)state{it.copy(packets=packets)}
        if(rawSaved<64&&packet.size in 12..4096){
            rawSaved++
            File(context.filesDir,"motion-sample.bin").appendBytes(byteArrayOf((packet.size and 255).toByte(),(packet.size ushr 8).toByte())+packet)
        }
        val descriptors=MotionCodec.services(packet)
        if(descriptors.isNotEmpty()){
            descriptors.forEach{services[it.id]=it}
            state{it.copy(sensorServices=services.values.sortedBy{v->v.id}.joinToString(" · "){v->"${v.id}:${v.name}"})}
        }
        MotionCodec.acknowledgement(packet)?.let{acknowledge(it)}
        MotionCodec.decode(packet,profileService)?.let{onMotion(it)}
    }
    @Synchronized fun onMotion(event:Event.Motion){
        if(!active)return
        val now=SystemClock.elapsedRealtime();poses++;rateCount++
        if(event.service>0)profileService=event.service
        latest=event.orientation;latestAt=now
        if(DeviceRepository.state.value.spatial.collecting)calibration.sample(event.orientation)
        // AOSP libheadtracking feeds the device quaternion into the drift compensator and uses
        // its output directly as the head pose relative to the stage origin: recent turns pass
        // through at once and an offset held for a long time decays with a 60s constant.
        // StageOrigin layers the bleed-to-zero re-anchor on top of that.
        val d=stage.onOrientation(now.toDouble(),event.orientation.x,event.orientation.y,event.orientation.z,event.orientation.w)
        // A placed phone re-anchors here, once the head has turned since and is still now.
        if(forwarding&&phoneAnchored&&gate.onOrientation(now.toDouble(),event.orientation.x,event.orientation.y,event.orientation.z,event.orientation.w))
            reanchorStage("phone placed")
        val raw=Quaternion(d[0],d[1],d[2],d[3]).rotationVector()
        val calibrated=matrix?.let{MotionCalibration.apply(it,raw)}
        val v:List<Double> = if(calibrated!=null) MotionCalibration.toHeadToStage(calibrated.toList()) else raw
        if(calibrated!=null){
            lastPose=now to v
            if(forwarding)poseQueue.trySend(now to v)
        }
        if(now-lastUi>200){
            lastUi=now
            state{it.copy(packets=packets,poses=poses,rate=(rateCount*1000/(now-rateAt).coerceAtLeast(1)).toInt(),vector=v,
                phoneDelta=stage.pendingDegrees(),reanchorArmed=gate.armed(),motionStatus=strings(R.string.receiving_quaternion, event.service))}
        }
    }
    fun acknowledge(ack:Event.MotionAcknowledgement){if(active)state{it.copy(acknowledgedService=ack.service,acknowledgementError=ack.error)}}
    @Synchronized fun calibrate(){
        val s=DeviceRepository.state.value.spatial
        if(!s.calibrationMode||s.calibrationPreparing||forwarding)return
        if(!active||SystemClock.elapsedRealtime()-latestAt>250){notice(text(R.string.keep_earbuds_connected));return}
        notice(text(""))
        if(!s.collecting){
            calibration.begin(latest!!);state{it.copy(collecting=true)}
        }else{
            if(!calibration.finish()){state{it.copy(collecting=false)};notice(text(R.string.calibration_motion_insufficient));return}
            val replacement=calibration.matrix()
            if(replacement!=null){
                matrix=replacement
                val d=DeviceRepository.state.value
                preferences.edit().putString("address",d.address).putString("model",d.model).putString("firmware",d.firmware)
                    .putString("matrix",matrix!!.joinToString(",")).apply()
                // Push the new matrix to the hub's motion engine right away.
                FrameworkBridge.publish();PodsService.refreshMotionConfig()
            }
            state{it.copy(collecting=false,calibrationStep=calibration.progress,calibrated=matrix!=null)}
            if(replacement!=null)stopMotion(text(R.string.calibration_saved))
            else if(calibration.progress==3){calibration=MotionCalibration();state{it.copy(calibrationStep=0)};notice(text(R.string.calibration_inconsistent))}
        }
        DeviceRepository.saveDiagnostics()
    }
    /**
     * Toggles "aim at phone": the stage origin is pinned to the phone's direction. Turning it on
     * pins the present facing at once. From then on a phone that is put down re-pins it smoothly
     * once the head is still; turning it off leaves the stage where it is. Persisted here so the
     * UI can show the state before the hub answers, and re-pushed to the hub on connect.
     */
    @Synchronized fun setPhoneAnchored(enabled:Boolean){
        modePrefs.edit().putBoolean("phone_anchored",enabled).apply()
        phoneAnchored=enabled
        // Turning it on is a deliberate act done while looking at the phone, so the present
        // facing becomes the phone's direction at once. Only an automatic re-pin after the
        // phone was put down bleeds, since nothing the user did asks for that move.
        if(enabled&&forwarding){stage.recenter();gate.reset();state{it.copy(phoneDelta=0.0,reanchorReason="aim at phone on",reanchoredAt=SystemClock.elapsedRealtime())}}
        syncPlacement()
        state{it.copy(phoneAnchored=enabled,phoneDelta=stage.pendingDegrees())}
        // The hub has its own pin for when this app is gone.
        PodsService.anchorToPhone(enabled)
    }

    @Synchronized fun recenter(){
        if(!forwarding||SystemClock.elapsedRealtime()-latestAt>250)return
        // The current pose becomes "straight ahead": the next sample is the stage's new origin
        // (AOSP recenter(), no bleed). With aim-at-phone this re-pins the phone to the present
        // facing at once, which is what the button asks for.
        stage.recenter();gate.reset()
        state{it.copy(phoneDelta=0.0)}
        notice(text(R.string.recentered))
    }
    fun forwarding(enabled:Boolean){scope.launch{
        if(!enabled){disableForwarding();refresh();return@launch}
        if(selfTesting||!active||matrix==null||SystemClock.elapsedRealtime()-latestAt>250){DeviceRepository.message(R.string.motion_and_calibration_required);return@launch}
        val generation=session
        val result=request(SpatialWire.START)
        if(!active||session!=generation){request(SpatialWire.STOP);return@launch}
        forwarding=result.getBoolean("ok")
        syncPlacement()
        state{it.copy(nativeActive=forwarding,status=result.getString("status",strings(R.string.system_tracking_start_failed)))}
        if(!forwarding)DeviceRepository.message(result.getString("status",strings(R.string.system_tracking_start_failed)))
        refresh()
    }}
    private suspend fun disableForwarding(){
        forwarding=false
        syncPlacement()
        request(SpatialWire.STOP)
        state{it.copy(nativeActive=false)}
    }
    @Synchronized fun controlOpened(wasReadback: Boolean) {
        if (!wasReadback) resumeTrackingAfterReadback = false
        refreshNow()
        // The earbuds came back after a drop or re-entry from range: restore head tracking
        // once the route and renderer report ready. A manual OFF clears the preference.
        if (modePrefs.getBoolean("head_tracking", false)) {
            val cleanup = cleanupJob
            val openedSession = session
            scope.launch {
                cleanup?.join()
                // A settings readback on (re)connect tears the motion session down and brings
                // the control channel straight back with a new session number. Racing it got
                // the fresh subscription cancelled moments after it started, and nothing ran
                // again. So follow the session: whenever it changes, start the wait over.
                var stable = openedSession
                withTimeoutOrNull(180000) {
                    while (isActive) {
                        val state = DeviceRepository.state.value
                        val settled = session == stable && !finishing && cleanupJob?.isActive != true
                        if (state.connected && state.spatial.available && settled) break
                        if (session != stable) stable = session
                        withTimeoutOrNull(3000) { wake.receive() }
                    }
                }
                synchronized(this@SpatialAudio) {
                    if (modePrefs.getBoolean("head_tracking", false)
                        && DeviceRepository.state.value.connected
                        && DeviceRepository.state.value.spatial.available
                        && !finishing
                        && !active && !trackingRequested && !forwarding) {
                        startTracking()
                    }
                }
            }
        }
    }
    @Synchronized fun wearing(event: Event.Wearing) {
        if (event.inEarCount == 0) {
            disconnected(lostControl = false)
        } else if (resumeTrackingAfterReadback) {
            val cleanup = cleanupJob
            scope.launch {
                cleanup?.join()
                synchronized(this@SpatialAudio) {
                    if (resumeTrackingAfterReadback && DeviceRepository.state.value.connected) {
                        resumeTrackingAfterReadback = false
                        startTracking()
                    }
                }
            }
        }
    }

    @Synchronized fun disconnected(lostControl: Boolean = true, forReadback: Boolean = false) {
        resumeTrackingAfterReadback = forReadback && (resumeTrackingAfterReadback || trackingRequested || forwarding)
        if (lostControl) ownershipTouched = false
        if (active || forwarding || trackingRequested || DeviceRepository.state.value.spatial.calibrationMode) {
            stopMotion(text(if (forReadback) R.string.reading_settings else R.string.tracking_stopped_removed))
        }
        if (!forReadback) stopPlayback()
    }
    private fun attributes()=AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER).build()

    fun playTest(anchor:Boolean=false){
        if(playbackJob?.isActive==true)return
        DeviceRepository.log(strings(R.string.stereo_test_request, scope.isActive))
        playbackJob=scope.launch(Dispatchers.IO){
            DeviceRepository.log(strings(R.string.stereo_test_start))
            var track:AudioTrack?=null
            try {
                if(audio.mode!=AudioManager.MODE_NORMAL)error(strings(R.string.end_call_before_test))
                val device=audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull{it.type==AudioDeviceInfo.TYPE_BLUETOOTH_A2DP&&it.address.equals(DeviceRepository.state.value.address,true)}
                    ?:error(strings(R.string.earbuds_not_audio_output))
                val format=AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
                val size=AudioTrack.getMinBufferSize(48000,AudioFormat.CHANNEL_OUT_STEREO,AudioFormat.ENCODING_PCM_16BIT)
                require(size>0){strings(R.string.pcm_format_rejected)}
                track=AudioTrack.Builder().setAudioAttributes(attributes()).setAudioFormat(format).setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(max(size,57600)).build()
                check(track.state==AudioTrack.STATE_INITIALIZED&&track.setPreferredDevice(device)){strings(R.string.test_output_lock_failed)}
                track.setVolume(0.35f);track.play()
                track.write(ShortArray(4800*2),0,4800*2,AudioTrack.WRITE_BLOCKING)
                delay(120)
                check(track.routedDevice?.id==device.id){strings(R.string.test_wrong_output)}
                state{it.copy(testPlaying=true,testStatus=strings(R.string.test_tone_airpods))}
                val labels=listOf(strings(R.string.channel_front_left),strings(R.string.channel_front_right))
                val seconds=if(anchor)20 else 2
                val channels=if(anchor)listOf(0)else listOf(0,1)
                for(channel in channels){
                    state{it.copy(testStatus=if(anchor)strings(R.string.front_anchor_test)else
                        strings(R.string.stereo_test_status, labels[channel]))}
                    for(chunk in 0 until seconds*10){
                        ensureActive()
                        check(audio.mode==AudioManager.MODE_NORMAL&&track.routedDevice?.id==device.id){strings(R.string.test_route_changed)}
                        val pcm=ShortArray(4800*2)
                        for(frame in 0 until 4800){
                            val t=(chunk*4800+frame)/48000.0
                            val fade=min(1.0,min(t/0.05,(seconds-t)/0.05)).coerceAtLeast(0.0)
                            val signal=if(anchor)(sin(2*PI*440*t)+sin(2*PI*733*t)+sin(2*PI*1173*t))/3
                                else sin(2*PI*440*t)
                            val sample=(signal*32767*0.1*fade).toInt().toShort()
                            if(anchor) {
                                pcm[frame*2]=sample
                                pcm[frame*2+1]=sample
                            } else pcm[frame*2+channel]=sample
                        }
                        check(track.write(pcm,0,pcm.size,AudioTrack.WRITE_BLOCKING)==pcm.size){strings(R.string.audio_write_interrupted)}
                    }
                }
                delay(300)
                state{it.copy(testStatus=strings(R.string.test_finished))}
            }catch(error:CancellationException){state{it.copy(testStatus=strings(R.string.test_stopped))};throw error}
            catch(error:Exception){state{it.copy(testStatus=strings(R.string.test_incomplete, error.message))}}
            finally {runCatching{track?.stop()};track?.release();state{it.copy(testPlaying=false)};DeviceRepository.saveDiagnostics()}
        }
    }
    fun stopPlayback(){playbackJob?.cancel()}
    fun selfTest(){scope.launch{
        if(active||forwarding||selfTesting){DeviceRepository.message(R.string.stop_motion_before_self_test);return@launch}
        selfTesting=true;state{it.copy(selfTesting=true,status=strings(R.string.bridge_self_test_running))}
        try {
            val result=request(SpatialWire.START)
            if(!result.getBoolean("ok"))error(result.getString("status",strings(R.string.creation_failed)))
            repeat(60){
                val reply=request(SpatialWire.POSE,Bundle().apply{putLong("captured",SystemClock.elapsedRealtime());putLong("sequence",++sequence);putFloatArray("vector",floatArrayOf(0f,0f,0f))})
                check(reply.getBoolean("ok")){reply.getString("status",strings(R.string.pose_submit_failed))}
                delay(50)
            }
            val status=request(SpatialWire.QUERY)
            val available=status.getBoolean("headAvailable")
            DeviceRepository.log(strings(R.string.bridge_self_test_log, status.getBoolean("nativeActive"), available))
            DeviceRepository.message(if(available)strings(R.string.bridge_self_test_passed)else strings(R.string.bridge_self_test_not_passed))
        }catch(error:Exception){DeviceRepository.message(R.string.bridge_self_test_failed, error.message)}
        finally{withContext(NonCancellable){request(SpatialWire.STOP)};selfTesting=false;state{it.copy(selfTesting=false)};refresh()}
    }}
    fun close(){
        observePlacement(false)
        if (observingAudioHost) {
            observingAudioHost = false
            try {
                context.unregisterReceiver(audioHostReady)
            } catch (error: RuntimeException) {
                DiagnosticLog.w("HyperPods-X", "Bluetooth audio host listener removal failed", error)
            }
        }
        if(active)write(MotionCodec.subscription(profileService,0,++requestSequence))
        if(ownershipTouched&&ownershipBefore==0)write(Aacp.control(6,listOf(0)))
        ownershipTouched=false;active=false;forwarding=false;trackingRequested=false
        playbackJob?.cancel();scope.cancel();poseQueue.close()
        // A separate bounded cleanup survives service coroutine cancellation; host also has a lease/death guard.
        CoroutineScope(Dispatchers.IO).launch{withTimeoutOrNull(2000){request(SpatialWire.STOP)}}
        state{it.copy(motionActive=false,nativeActive=false,testPlaying=false,collecting=false,rate=0,
            trackingRequested=false,trackingStarting=false,stopping=false,calibrationMode=false,calibrationPreparing=false,
            modeChanging=false,requestedMode=null)}
    }
}
