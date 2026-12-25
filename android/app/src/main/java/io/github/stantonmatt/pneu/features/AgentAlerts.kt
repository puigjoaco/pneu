package io.github.stantonmatt.pneu.features

import android.app.*
import android.content.*
import android.hardware.*
import android.media.AudioManager
import android.os.*
import androidx.core.app.NotificationCompat
import com.google.gson.*
import io.github.stantonmatt.pneu.*
import io.github.stantonmatt.pneu.R
import io.github.stantonmatt.pneu.data.AgentAlert
import io.github.stantonmatt.pneu.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.*
import java.time.*
import java.time.format.DateTimeFormatter

/** Durable phone authority. All choices/receipt ingestion/timers pass the same lock. */
class AgentAlerts(private val context:Context,private val app:AppGraph=context.graph) {
    val sleep=SleepGate(context)
    private val machine=AgentAlertMachine()
    internal val desktops=DesktopAlerts()
    private val lock=Mutex()
    private val dao get()=app.database.agentAlerts()
    private val audio=AgentAlertAudio(context){preempted()}
    private val wake=AgentAlertWake(context)
    private val nm=context.getSystemService(NotificationManager::class.java)
    private val am=context.getSystemService(AudioManager::class.java)
    private val sensors=context.getSystemService(SensorManager::class.java)
    private val mutable=MutableStateFlow<List<AgentAlert>>(emptyList())
    val records=mutable.asStateFlow()
    private val current=MutableStateFlow<AgentAlert?>(null)
    val active=current.asStateFlow()
    private val retired=MutableStateFlow<AgentAlert?>(null)
    val withdrawnScreen=retired.asStateFlow()
    var covered=false;private set
    var visible=false
    var optionsAfter=0L;private set
    val position get()=if(testSession.row!=null)1 else machine.position
    val total get()=if(testSession.row!=null)1 else machine.total
    private var job:Job?=null
    private var owner:CoroutineScope?=null
    private val call=AgentCallGate()
    private val testSession=AgentAlertTestSession()
    private var testJob:Job?=null
    private var sleeping=false
    @Volatile private var idle=false
    private var playingKey:String?=null
    private var notificationSignature=""
    private val proximity=object:SensorEventListener {
        override fun onSensorChanged(e:SensorEvent){covered=e.values[0]<e.sensor.maximumRange}
        override fun onAccuracyChanged(s:Sensor?,accuracy:Int){}
    }
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_OFF -> if (!covered) silence(false)
                Intent.ACTION_USER_PRESENT -> refresh()
            }
        }
    }
    private val callListener=AudioManager.OnModeChangedListener {refresh()}
    fun attach(scope:CoroutineScope) {
        if(owner!=null)return
        owner=scope
        val events = IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_USER_PRESENT) }
        // Both actions are protected broadcasts. USER_PRESENT comes from
        // SystemUI, which can run under a different UID than the system.
        context.registerReceiver(screen, events, Context.RECEIVER_EXPORTED)
        sensors.getDefaultSensor(Sensor.TYPE_PROXIMITY)?.let {sensors.registerListener(proximity,it,SensorManager.SENSOR_DELAY_NORMAL)}
        am.addOnModeChangedListener(context.mainExecutor,callListener)
        createChannels()
        job=scope.launch {
            var fullPass=0L
            while(isActive) {
                val now=SystemClock.elapsedRealtime()
                // With nothing open only the sleep gate needs the tick, to notice a phone in use when the night ends.
                runCatching {if(idle && now<fullPass)sleep.asleep() else {reconcile();fullPass=now+3_600_000}}
                delay(1000)
            }
        }
    }
    fun detach() {
        job?.cancel();job=null;owner=null
        runCatching {context.unregisterReceiver(screen)};sensors.unregisterListener(proximity);am.removeOnModeChangedListener(callListener)
        testJob?.cancel();testJob=null;testSession.clear()
        audio.stop();playingKey=null;nm.cancel(RING_ID);notificationSignature=""
    }
    fun refresh(){(owner ?: app.scope).launch {reconcile()}}
    private fun publishRows(rows:List<AgentAlert>){if(Gson().toJson(mutable.value)!=Gson().toJson(rows))mutable.value=rows.map {copy(it)}}
    private fun copy(row:AgentAlert)=Gson().fromJson(Gson().toJson(row),AgentAlert::class.java)
    private fun save(row:AgentAlert) {
        if(row.state in setOf("done","withdrawn","expired") && row.finishedAt==0L)row.finishedAt=System.currentTimeMillis()
        val previous=dao.find(row.peerId,row.id)
        if(previous==null || Gson().toJson(previous)!=Gson().toJson(row)) {
            row.stateSeq=maxOf(row.stateSeq,previous?.stateSeq ?: 0)+1
            dao.save(row)
        }
    }
    private fun preempted() {
        val interrupted=current.value?.let {it.peerId to it.id}
        playingKey=null
        (owner ?: app.scope).launch(Dispatchers.IO){lock.withLock {
            testSession.silence()
            interrupted?.let {dao.find(it.first,it.second)}?.let {row->machine.silence(row,System.currentTimeMillis(),false);save(row)}
            reconcileLocked()
        }}
    }
    suspend fun currentWireState(peer:String,id:String):JsonObject?=withContext(Dispatchers.IO){lock.withLock {dao.find(peer,id)?.let(::wireState)}}
    suspend fun refreshNow()=reconcile()
    private suspend fun reconcile()=withContext(Dispatchers.IO){lock.withLock {reconcileLocked()}}
    private suspend fun reconcileLocked() {
        val now=System.currentTimeMillis()
        testSession.row?.let {local->
            idle=false;testSession.tick(now)
            withContext(Dispatchers.Main.immediate) {
                if(local.state=="ringing" && playingKey!=machine.key(local)) {
                    audio.stop();playingKey=null
                    runCatching {audio.start();playingKey=machine.key(local)}.onFailure {audio.stop()}
                }else if(local.state!="ringing"){audio.stop();playingKey=null}
                current.value=copy(local);notification(local,listOf(local),test=true)
            }
            return
        }
        dao.prune(now-30L*24*60*60*1000);val rows=dao.all();sleeping=sleep.asleep()
        val inCall=am.mode in setOf(AudioManager.MODE_IN_CALL,AudioManager.MODE_IN_COMMUNICATION,AudioManager.MODE_RINGTONE,AudioManager.MODE_CALL_SCREENING)
        val waitingCall=call.waiting(inCall,android.os.SystemClock.elapsedRealtime())
        val before=rows.associate {machine.key(it) to Gson().toJson(it)}
        if(!sleeping && rows.any {it.waitedSleep}){MorningAlertSummary.show(context,rows);for(row in rows)row.waitedSleep=false}
        val handoff=machine.handoffSilenced
        val desktop=desktops.update(rows,machine,now,SystemClock.elapsedRealtime(),quiet=sleeping || waitingCall)
        val row=machine.reconcile(rows,now,sleeping,waitingCall,visible,desktop)
        // Both updates and deletions survive denied provider access and process restart.
        for(r in rows)retryAlertCalendar(r,{AgentAlertCalendar(context).save(it,sleep.settings.getLong("calendar",-1),keepDay=true)},{AgentAlertCalendar(context).remove(it)})
        for(r in rows)if(before[machine.key(r)]!=Gson().toJson(r))save(r)
        publishRows(rows)
        // A calendar that refuses an edit is retried by every pass, not by this tick.
        idle=rows.none {machine.live(it) || it.waitedSleep}
        val deadlines=rows.filter {machine.live(it)}.flatMap {r->listOfNotNull(r.expiry.takeIf {it>now},r.nextAt.takeIf {it>now && r.state !in setOf("waiting_call","waiting_sleep","queued")})}.toMutableList()
        if(!sleeping && !waitingCall)deadlines.addAll(desktop.values)
        if(waitingCall && !inCall)deadlines.add(now+3000)
        if(rows.any {machine.live(it)})AgentAlertWake.nextWindowBoundary(sleep)?.let(deadlines::add)
        wake.schedule(deadlines.minOrNull())
        withContext(Dispatchers.Main.immediate) {
            val key=row?.let(machine::key)
            val ring=row?.state=="ringing"
            if(playingKey!=null && (!ring || playingKey!=key)){audio.stop();playingKey=null}
            if(ring && playingKey==null) {
                try {audio.start();playingKey=key}catch(_:Exception){audio.stop()}
            }
            if(handoff && row!=null && current.value?.let(machine::key)!=key)context.getSystemService(VibratorManager::class.java).defaultVibrator.vibrate(VibrationEffect.createOneShot(150,VibrationEffect.DEFAULT_AMPLITUDE))
            if(current.value?.let(machine::key)!=key || current.value?.state!=row?.state)optionsAfter=SystemClock.elapsedRealtime()+if(handoff)500 else 400
            current.value=row?.let(::copy)
            notification(row,rows)
        }
    }
    suspend fun receive(peer:String,computer:String,payload:JsonObject):AgentAlert=withContext(Dispatchers.IO){lock.withLock {
        AgentAlertWire.validate(Type.ALERT,payload)
        val id=payload["id"].asString;val existing=dao.find(peer,id)
        val row=existing ?: AgentAlert().apply {peerId=peer;this.id=id;this.computer=computer;receivedAt=System.currentTimeMillis();this.payload=payload.toString();expiry=payload["expiry"].asLong}
        val revision=payload["created"].asLong
        if(revision<maxOf(row.observedRevision,JsonParser.parseString(row.payload).asJsonObject["created"].asLong))return@withLock row
        row.observedRevision=revision
        if(payload["op"].asString=="withdraw") {
            if(row.state !in setOf("done","expired")){
                row.state="withdrawn";row.nextAt=0;row.calendarPending=false;runCatching {AgentAlertCalendar(context).remove(row)}
                if(visible && current.value?.id==row.id && current.value?.peerId==row.peerId){
                    retired.value=copy(row)
                    app.scope.launch {delay(2000);if(retired.value?.id==row.id && retired.value?.peerId==row.peerId)retired.value=null}
                }
            }
        } else if(existing==null) {
            val ref=payload["thread_ref"]?.asString
            if(ref!=null)for(old in dao.all())if(old.peerId==peer && old.id!=id && machine.live(old) && JsonParser.parseString(old.payload).asJsonObject["thread_ref"]?.asString==ref){machine.choose(old,"withdrawn",System.currentTimeMillis());runCatching {AgentAlertCalendar(context).remove(old)};save(old)}
        } else if(row.state=="withdrawn") {
            // Computers offer only pending alerts: another phone had this one, and it is gone.
            reopen(row);row.receivedAt=System.currentTimeMillis();row.payload=payload.toString();row.expiry=payload["expiry"].asLong
        } else if(row.state !in setOf("done","expired") && payload["created"].asLong>=JsonParser.parseString(row.payload).asJsonObject["created"].asLong && row.payload!=payload.toString()) {
            row.payload=payload.toString();row.expiry=payload["expiry"].asLong
            if(row.state=="calendar")row.calendarPending=true
        }
        save(row);reconcileLocked();requireNotNull(dao.find(peer,id))
    }}
    fun wireState(row:AgentAlert):JsonObject {
        val state=agentAlertReportedState(row.state)
        return json("id" to row.id,"created" to maxOf(row.observedRevision,JsonParser.parseString(row.payload).asJsonObject["created"].asLong),"seq" to row.stateSeq,"state" to state).apply {if(state=="snoozed")addProperty("until",row.nextAt);if(state=="calendar")addProperty("day",row.calendarDay)}
    }
    fun silence(visible:Boolean=true,checkProximity:Boolean=true) {
        if(covered && checkProximity)return
        (owner ?: app.scope).launch(Dispatchers.IO){lock.withLock {
            testSession.silence()
            current.value?.let {active->dao.find(active.peerId,active.id)?.let {row->machine.silence(row,System.currentTimeMillis(),visible);save(row)}}
            reconcileLocked()
        }}
    }
    fun open(peer:String,id:String) {
        (owner ?: app.scope).launch(Dispatchers.IO){lock.withLock {
            if(testSession.row?.let {it.peerId==peer && it.id==id}==true){testSession.silence();reconcileLocked();return@withLock}
            val selected=dao.find(peer,id) ?: return@withLock
            openAlertSilently(machine,selected,System.currentTimeMillis())
            save(selected);reconcileLocked()
        }}
    }
    suspend fun choose(row:AgentAlert,state:String,minutes:Int=0,calendarId:Long?=null)=withContext(Dispatchers.IO){lock.withLock {
        if(testSession.row?.let(machine::key)==machine.key(row)) {
            testSession.finish();reconcileLocked();return@withLock true
        }
        val saved=dao.find(row.peerId,row.id) ?: return@withLock false
        if(saved.state in setOf("done","withdrawn","expired"))return@withLock false
        // Permission/settings UI may change ringing -> between_rings. Identity and
        // terminal protection matter; a presentation snapshot is not a revision guard.
        if(state!="calendar" && (saved.state!=row.state || saved.nextAt!=row.nextAt))return@withLock false
        if(state=="calendar")saved.calendarDay=AgentAlertCalendar(context).save(saved,requireNotNull(calendarId))
        else if(state=="done")runCatching {AgentAlertCalendar(context).remove(saved)}
        saved.calendarPending=false;machine.choose(saved,state,System.currentTimeMillis(),minutes);save(saved);reconcileLocked();true
    }}
    suspend fun undoDone(previous:AgentAlert,deadline:Long)=withContext(Dispatchers.IO){lock.withLock {
        if(SystemClock.elapsedRealtime()>deadline)return@withLock
        val saved=dao.find(previous.peerId,previous.id) ?: return@withLock
        if(saved.state!="done" || saved.payload!=previous.payload)return@withLock
        val restored=copy(previous).apply {stateSeq=saved.stateSeq;observedRevision=saved.observedRevision;finishedAt=0}
        if(previous.state=="calendar"){restored.eventId=0;restored.calendarDay=AgentAlertCalendar(context).save(restored,sleep.settings.getLong("calendar",-1),keepDay=true)}
        save(restored);reconcileLocked()
    }}
    suspend fun forget(peer:String)=withContext(Dispatchers.IO){lock.withLock {
        val rows=dao.all().filter {it.peerId==peer && it.state !in setOf("done","withdrawn","expired")}
        if(rows.isEmpty())return@withLock
        for(row in rows){row.nextAt=if(row.state=="calendar")UNPAIRED_EVENT else UNPAIRED;row.state="withdrawn";row.calendarPending=false;runCatching {AgentAlertCalendar(context).remove(row)};save(row)}
        reconcileLocked()
    }}
    /** The pairing is back, and so is what unpairing withdrew here, unless its computer withdraws it. */
    suspend fun pairedAgain(peer:String)=withContext(Dispatchers.IO){lock.withLock {
        val rows=dao.all().filter {it.peerId==peer && it.state=="withdrawn" && it.nextAt in setOf(UNPAIRED,UNPAIRED_EVENT)}
        if(rows.isEmpty())return@withLock
        for(row in rows) {
            val event=row.nextAt==UNPAIRED_EVENT
            reopen(row);if(event) {row.state="calendar";row.calendarPending=true}
            save(row)
        }
        reconcileLocked()
    }}
    private fun reopen(row:AgentAlert) {row.state="queued";row.nextAt=0;row.queuedAt=0;row.finishedAt=0}
    fun test() {
        if(testJob?.isActive==true || testSession.row!=null)return
        testJob=(owner ?: app.scope).launch {
            delay(5000)
            withContext(Dispatchers.IO){lock.withLock {
                current.value?.let {dao.find(it.peerId,it.id)}?.let {machine.silence(it,System.currentTimeMillis(),false);save(it)}
                val now=System.currentTimeMillis()
                testSession.start(AgentAlert().apply {
                    peerId="local-test";id=randomId();computer="Pneu";receivedAt=now;expiry=now+43_200_000
                    payload=json("id" to id,"op" to "show","emoji" to "🔔","project" to "Pneu","thread" to context.getString(R.string.agent_alert_test_thread),"line1" to context.getString(R.string.agent_alert_test_line1),"line2" to context.getString(R.string.agent_alert_test_line2),"created" to now,"expiry" to expiry).toString()
                },now)
                reconcileLocked()
            }}
            withContext(Dispatchers.Main.immediate){context.startActivity(Intent(context,AgentAlertActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("test",true))}
        }
    }
    fun leaveTest(){(owner ?: app.scope).launch(Dispatchers.IO){lock.withLock {
        if(testSession.row!=null){testSession.clear();audio.stop();playingKey=null;reconcileLocked()}
    }}}
    private fun createChannels() {
        for((id,name,importance) in listOf(Triple("agent_alert_ring",R.string.channel_agent_alert_ring,NotificationManager.IMPORTANCE_HIGH),Triple("agent_alert_waiting",R.string.channel_agent_alert_waiting,NotificationManager.IMPORTANCE_LOW),Triple("agent_alert_summary",R.string.channel_agent_alert_summary,NotificationManager.IMPORTANCE_DEFAULT)))nm.createNotificationChannel(NotificationChannel(id,context.getString(name),importance).apply {setSound(null,null);enableVibration(false);if(id=="agent_alert_ring")setBypassDnd(true)})
    }
    private fun notification(row:AgentAlert?,rows:List<AgentAlert>,test:Boolean=false) {
        val shown=row ?: rows.firstOrNull {it.state=="waiting_call"} ?: rows.filter {it.state=="snoozed"}.minByOrNull {it.nextAt}
        if(shown==null || sleeping && !test || test && shown.state=="done"){nm.cancel(RING_ID);notificationSignature="";return}
        val signature=agentAlertNotificationSignature(shown)
        if(signature==notificationSignature)return
        notificationSignature=signature
        val ring=shown.state=="ringing"
        val open=Intent(context,AgentAlertActivity::class.java).putExtra("peer",shown.peerId).putExtra("id",shown.id).putExtra("notification",true).putExtra("test",test)
        val full=Intent(context,AgentAlertActivity::class.java).putExtra("peer",shown.peerId).putExtra("id",shown.id).putExtra("test",test)
        val pending=PendingIntent.getActivity(context,90,open,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val fullPending=PendingIntent.getActivity(context,91,full,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val dismissed=PendingIntent.getBroadcast(context,92,Intent(context,AgentAlertSilenceReceiver::class.java),PendingIntent.FLAG_IMMUTABLE)
        val detail=if(shown.state=="waiting_call")context.getString(R.string.agent_alert_after_call) else if(!ring)context.getString(R.string.agent_alert_rings_again_at,alertTime(shown.nextAt)) else ""
        nm.notify(RING_ID,NotificationCompat.Builder(context,if(ring)"agent_alert_ring" else "agent_alert_waiting").setSmallIcon(R.drawable.ic_agent_alert)
            .setColor(0xFFD52336.toInt())
            .setContentTitle(alertHeader(shown)).setContentText(alertLines(shown)).setStyle(NotificationCompat.BigTextStyle().bigText(listOf(alertLines(shown),detail).filter {it.isNotEmpty()}.joinToString("\n")))
            .setContentIntent(pending).setDeleteIntent(dismissed).setCategory(NotificationCompat.CATEGORY_ALARM).setVisibility(NotificationCompat.VISIBILITY_PUBLIC).setOngoing(!ring).setSilent(!ring).setShowWhen(false)
            .apply {if(ring && nm.canUseFullScreenIntent())setFullScreenIntent(fullPending,true)}.build())
    }
    companion object {
        const val RING_ID=90
        /** nextAt of a copy that unpairing withdrew, not its computer: an open one, or one saved in Calendar. */
        private const val UNPAIRED=-1L
        private const val UNPAIRED_EVENT=-2L
    }
}
class AgentAlertSilenceReceiver:BroadcastReceiver(){override fun onReceive(c:Context,i:Intent){c.graph.agentAlerts.silence(false)}}
internal fun alertHeader(row:AgentAlert):String {
    val content=JsonParser.parseString(row.payload).asJsonObject
    val emoji=content["emoji"]?.asString?.trim() ?: "🔔"
    val thread=content["thread"]?.asString ?: content["project"].asString
    return "$emoji ${thread.trim()}"
}
internal fun alertLines(row:AgentAlert):String=JsonParser.parseString(row.payload).asJsonObject.let {o->listOfNotNull(o["line1"]?.asString,o["line2"]?.asString).joinToString("\n")}
internal fun alertTime(time:Long)=Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))

/** Provider errors retain intent for the next reconciliation, including after restart. */
internal fun retryAlertCalendar(row:AgentAlert,update:(AgentAlert)->String,remove:(AgentAlert)->Unit) {
    if(row.state=="calendar" && row.calendarPending)runCatching {row.calendarDay=update(row);row.calendarPending=false}
    if(row.state in setOf("done","withdrawn","expired")) {
        row.calendarPending=false
        if(row.eventId>0)runCatching {remove(row)}
    }
}
internal fun openAlertSilently(machine:AgentAlertMachine,row:AgentAlert,now:Long) {
    if(row.state in setOf("between_rings","ringing","silenced")) {
        machine.silence(row,now,true);row.state="silenced"
    }
}
internal fun agentAlertNotificationSignature(row:AgentAlert)="${row.peerId}:${row.id}:${row.state}:${row.nextAt}:${row.payload}"
