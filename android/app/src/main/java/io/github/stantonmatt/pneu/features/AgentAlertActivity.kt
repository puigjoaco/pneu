package io.github.stantonmatt.pneu.features

import android.Manifest
import android.app.KeyguardManager
import android.content.*
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.*
import androidx.activity.*
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.lifecycleScope
import io.github.stantonmatt.pneu.*
import io.github.stantonmatt.pneu.R
import io.github.stantonmatt.pneu.data.AgentAlert
import io.github.stantonmatt.pneu.ui.*
import kotlinx.coroutines.*

class AgentAlertActivity:ComponentActivity() {
    private val snackbar=SnackbarHostState()
    private var calendarRow:AgentAlert?=null
    private var error by mutableStateOf(false)
    private var confirmation by mutableStateOf("")
    private var confirmationRow by mutableStateOf<AgentAlert?>(null)
    private var calendars by mutableStateOf<List<AlertCalendarChoice>>(emptyList())
    private var touchConsumed=false
    private var keepAwake:Job?=null
    private val permissions=registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {result->if(result.values.all {it})calendarRow?.let(::saveCalendar) else error=true}
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState);setShowWhenLocked(true);setTurnScreenOn(true);enableEdgeToEdge()
        if(intent.getBooleanExtra("notification",false))openNotification()
        onBackPressedDispatcher.addCallback(this){graph.agentAlerts.silence(false);finish()}
        setContent {
            val manager=graph.agentAlerts;val active by manager.active.collectAsState();val rows by manager.records.collectAsState();val retired by manager.withdrawnScreen.collectAsState()
            val historical=intent.getBooleanExtra("history",false)
            val selected=(if(!historical)retired else null) ?: confirmationRow ?: if(historical)rows.find {it.id==intent.getStringExtra("id") && it.peerId==intent.getStringExtra("peer")} else active ?: rows.find {it.id==intent.getStringExtra("id") && it.peerId==intent.getStringExtra("peer")}
            var previousState by remember {mutableStateOf<String?>(null)}
            LaunchedEffect(selected?.state) {
                val wasVisible=previousState in setOf("ringing","silenced","between_rings")
                previousState=selected?.state
                if(!historical && selected?.peerId!="local-test" && (selected?.state=="waiting_sleep" || selected?.state in setOf("done","expired"))){finish()}
                if(selected?.state=="waiting_call" && (wasVisible || !intent.getBooleanExtra("notification",false) && !historical))finish()
                if(selected?.state=="withdrawn" && !historical){delay(2000);if(manager.active.value==null)finish()}
                if(selected==null && rows.isNotEmpty())finish()
            }
            PneuTheme {
                Box(Modifier.fillMaxSize()) {
                selected?.let {row->AgentAlertScreen(row,manager.position,manager.total,error,confirmation,
                    later={minutes->choose(row,"snoozed",minutes)},calendar={if(row.peerId=="local-test")choose(row,"calendar")else{calendarRow=row;requestCalendar()}},done={choose(row,"done")},back={error=false},retry={requestCalendar()})}
                SnackbarHost(snackbar,Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
                }
                if(calendars.isNotEmpty())AlertDialog(onDismissRequest={calendars=emptyList()},title={Text(getString(R.string.agent_alert_choose_calendar))},text={Column {calendars.forEach {choice->TextButton(onClick={manager.sleep.settings.edit().putLong("calendar",choice.id).apply();calendars=emptyList();calendarRow?.let(::saveCalendar)}){Text("${choice.account} · ${choice.name}")}}}},confirmButton={})
            }
        }
    }
    override fun onNewIntent(intent:Intent){super.onNewIntent(intent);setIntent(intent);if(intent.getBooleanExtra("notification",false))openNotification()}
    private fun openNotification(){intent.getStringExtra("peer")?.let {peer->intent.getStringExtra("id")?.let {graph.agentAlerts.open(peer,it)}}}
    override fun onResume(){super.onResume();graph.agentAlerts.visible=true;awake()}
    override fun onPause(){if(intent.getBooleanExtra("test",false))graph.agentAlerts.leaveTest();graph.agentAlerts.visible=false;graph.agentAlerts.silence(false);super.onPause()}
    override fun onDestroy(){keepAwake?.cancel();super.onDestroy()}
    private fun awake(){window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);keepAwake?.cancel();keepAwake=lifecycleScope.launch {delay(60_000);window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)}}
    override fun dispatchTouchEvent(event:MotionEvent):Boolean {
        if(graph.agentAlerts.covered)return true
        if(event.action==MotionEvent.ACTION_DOWN){awake();touchConsumed=graph.agentAlerts.active.value?.state=="ringing" || SystemClock.elapsedRealtime()<graph.agentAlerts.optionsAfter;if(graph.agentAlerts.active.value?.state=="ringing")graph.agentAlerts.silence()}
        if(touchConsumed){if(event.action in setOf(MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL))touchConsumed=false;return true}
        return super.dispatchTouchEvent(event)
    }
    override fun onKeyDown(keyCode:Int,event:KeyEvent?):Boolean {
        if(keyCode in setOf(KeyEvent.KEYCODE_VOLUME_DOWN,KeyEvent.KEYCODE_VOLUME_UP,KeyEvent.KEYCODE_POWER)){graph.agentAlerts.silence(checkProximity=false);return true}
        return super.onKeyDown(keyCode,event)
    }
    private fun choose(row:AgentAlert,state:String,minutes:Int=0) {
        lifecycleScope.launch {
            runCatching {graph.agentAlerts.choose(row,state,minutes)}.onSuccess {applied->
                if(!applied){error=true;return@onSuccess}
                if(row.peerId=="local-test") {
                    confirmationRow=row;confirmation=getString(R.string.agent_alert_test_done);delay(1500)
                    graph.agentAlerts.leaveTest();finish();return@onSuccess
                }
                if(state=="done") {
                    if(intent.getBooleanExtra("history",false)) {
                        val deadline=SystemClock.elapsedRealtime()+4000
                        if(offerAgentAlertUndo(snackbar,getString(R.string.agent_alert_done_snack),getString(R.string.action_undo)))graph.agentAlerts.undoDone(row,deadline)
                    }else if(graph.agentAlerts.active.value==null)finish()
                }
                else {confirmationRow=row;confirmation=getString(R.string.agent_alert_rings_again_at,alertTime(System.currentTimeMillis()+minutes*60_000L));delay(1500);confirmation="";confirmationRow=null;if(graph.agentAlerts.active.value==null || intent.getBooleanExtra("history",false))finish()}
            }.onFailure {error=true}
        }
    }
    private fun requestCalendar() {
        val km=getSystemService(KeyguardManager::class.java)
        if(km.isKeyguardLocked){km.requestDismissKeyguard(this,object:KeyguardManager.KeyguardDismissCallback(){override fun onDismissSucceeded(){requestCalendar()}});return}
        if(!granted(Manifest.permission.WRITE_CALENDAR) || !granted(Manifest.permission.READ_CALENDAR)) {
            if(PermissionRequests.settings(this,Manifest.permission.WRITE_CALENDAR)){startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$packageName")));return}
            PermissionRequests.mark(this,Manifest.permission.WRITE_CALENDAR);permissions.launch(arrayOf(Manifest.permission.READ_CALENDAR,Manifest.permission.WRITE_CALENDAR));return
        }
        calendarRow?.let(::saveCalendar)
    }
    private fun saveCalendar(row:AgentAlert) {lifecycleScope.launch {
        runCatching {
            val choices=withContext(Dispatchers.IO){AgentAlertCalendar(this@AgentAlertActivity).choices()}
            check(choices.isNotEmpty()){getString(R.string.agent_alert_no_calendar)}
            val saved=graph.agentAlerts.sleep.settings.getLong("calendar",-1)
            val selected=choices.find {it.id==saved} ?: choices.singleOrNull()
            if(selected==null){calendars=choices;return@launch}
            graph.agentAlerts.sleep.settings.edit().putLong("calendar",selected.id).apply()
            check(graph.agentAlerts.choose(row,"calendar",calendarId=selected.id))
            val day=graph.agentAlerts.records.value.find {it.id==row.id && it.peerId==row.peerId}?.calendarDay
            confirmationRow=row
            confirmation=getString(R.string.agent_alert_saved_calendar)+"\n"+when(day){java.time.LocalDate.now().toString()->getString(R.string.agent_alert_today_all_day);java.time.LocalDate.now().plusDays(1).toString()->getString(R.string.agent_alert_tomorrow_all_day);else->day.orEmpty()}
            error=false;delay(1500);confirmation="";confirmationRow=null
            if(graph.agentAlerts.active.value==null || intent.getBooleanExtra("history",false))finish()
        }.onFailure {error=true}
    }}
}
@Composable internal fun AgentAlertScreen(row:AgentAlert,position:Int,total:Int,error:Boolean,confirmation:String,later:(Int)->Unit,calendar:()->Unit,done:()->Unit,back:()->Unit,retry:()->Unit) {
    val c=LocalPneuColors.current;val ringing=row.state=="ringing";val withdrawn=row.state=="withdrawn"
    val r=androidx.compose.ui.platform.LocalResources.current
    BoxWithConstraints(Modifier.fillMaxSize().background(c.bg).systemBarsPadding().padding(horizontal=24.dp)) {
        val height=maxHeight;val width=maxWidth
        val content=com.google.gson.JsonParser.parseString(row.payload).asJsonObject
        val project=listOfNotNull(content["emoji"]?.asString,content["project"]?.asString).joinToString(" ")
        val thread=content["thread"]?.asString
        val textSize=if(height<750.dp || alertLines(row).length>170)22.sp else 26.sp
        if(total>1)Text(r.getString(R.string.agent_alert_position,position,total),Modifier.align(Alignment.TopCenter).padding(top=16.dp),style=PneuType.caption,color=c.text2)
        Column(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(top=if(height<700.dp)56.dp else 110.dp),horizontalAlignment=Alignment.CenterHorizontally) {
            Box(Modifier.size(if(height<700.dp)140.dp else 224.dp).border(2.dp,c.dangerFill.copy(alpha=.18f),CircleShape),contentAlignment=Alignment.Center) {
                Box(Modifier.size(164.dp).border(2.dp,c.dangerFill.copy(alpha=.24f),CircleShape),contentAlignment=Alignment.Center) {
                    Box(Modifier.size(84.dp).background(if(withdrawn)c.fill else c.dangerFill,RoundedCornerShape(26.dp)),contentAlignment=Alignment.Center){Symbol(R.drawable.ic_agent_alert,modifier=Modifier.size(44.dp),tint=c.onAccent)}
                }
            }
            Spacer(Modifier.height(20.dp))
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.Center) {
                Text(project,Modifier.widthIn(max=if(thread==null)width else width*.62f),maxLines=1,overflow=TextOverflow.Ellipsis,fontSize=17.sp,fontWeight=FontWeight.SemiBold,color=c.text2)
                if(thread!=null)Text(" · $thread",Modifier.weight(1f,fill=false),maxLines=1,overflow=TextOverflow.Ellipsis,fontSize=17.sp,fontWeight=FontWeight.SemiBold,color=c.text2)
            }
            Spacer(Modifier.height(14.dp))
            Column(Modifier.heightIn(max=if(ringing){if(height<700.dp)190.dp else 300.dp}else (height-(if(height<700.dp)56.dp else 110.dp)-(if(height<700.dp)140.dp else 224.dp)-288.dp).coerceAtLeast(80.dp)).then(if(!ringing)Modifier.verticalScroll(rememberScrollState())else Modifier),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
                alertLines(row).split('\n').forEach {Text(it,fontSize=textSize,lineHeight=(textSize.value+6).sp,fontWeight=FontWeight.SemiBold,color=c.text,textAlign=TextAlign.Center)}
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom=24.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(10.dp)) {
            when {
                withdrawn->Text(r.getString(R.string.agent_alert_withdrawn),color=c.text2)
                confirmation.isNotEmpty()->Text(confirmation,color=c.accentText)
                error->{Text(r.getString(R.string.agent_alert_save_failed),color=c.text);PneuButton(retry,Modifier.fillMaxWidth(),kind=ButtonKind.Tonal){Text(r.getString(if(!androidx.compose.ui.platform.LocalContext.current.granted(Manifest.permission.WRITE_CALENDAR))R.string.action_allow else R.string.action_try_again))};PneuButton(back,kind=ButtonKind.Text){Text(r.getString(R.string.agent_alert_back))}}
                ringing->Text(r.getString(R.string.agent_alert_tap_to_silence),color=c.text2)
                row.state !in setOf("done","expired")-> {
                    Text(r.getString(R.string.agent_alert_later),style=PneuType.caption,color=c.text2)
                    Row(horizontalArrangement=Arrangement.spacedBy(10.dp)){for((minutes,label) in listOf(5 to R.string.agent_alert_later_5,15 to R.string.agent_alert_later_15,60 to R.string.agent_alert_later_60))PneuButton({later(minutes)},Modifier.weight(1f).height(48.dp),kind=ButtonKind.Neutral){Text(r.getString(label))}}
                    if(row.state!="calendar")PneuButton(calendar,Modifier.fillMaxWidth().height(56.dp),kind=ButtonKind.Tonal){Text(r.getString(R.string.agent_alert_save_calendar))}
                    PneuButton(done,Modifier.fillMaxWidth().height(56.dp),kind=ButtonKind.Tonal){Text(r.getString(R.string.agent_alert_done))}
                }
            }
        }
    }
}

/** Detail stays open; the explicit deadline also bounds accessibility-extended snackbars. */
internal suspend fun offerAgentAlertUndo(host:SnackbarHostState,done:String,undo:String):Boolean =
    withTimeoutOrNull(4000) {host.showSnackbar(done,undo,duration=SnackbarDuration.Indefinite)}==SnackbarResult.ActionPerformed
