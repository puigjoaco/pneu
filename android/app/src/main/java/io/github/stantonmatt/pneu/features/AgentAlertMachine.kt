package io.github.stantonmatt.pneu.features

import io.github.stantonmatt.pneu.data.AgentAlert
import java.time.LocalDate
import java.time.LocalTime

/** Pure transitions over durable rows; only one row owns a ringing/options cycle. */
internal class AgentAlertMachine {
    var active:String?=null
    var handoffSilenced=false
    var position=0
    var total=0
    fun key(row:AgentAlert)="${row.peerId}:${row.id}"
    fun live(row:AgentAlert)=row.state !in setOf("calendar","done","withdrawn","expired")
    fun reconcile(rows:List<AgentAlert>,now:Long,sleep:Boolean,call:Boolean,visible:Boolean=false,desktop:Map<String,Long> = emptyMap()):AgentAlert? {
        for(row in rows) {
            if(row.queuedAt==0L)row.queuedAt=if(row.state=="snoozed")row.nextAt else row.receivedAt
            if(live(row) && row.expiry<=now){row.state="expired";row.nextAt=0}
            if(!live(row))continue
            when {
                row.state=="snoozed" && row.nextAt>now->{}
                sleep->{row.state="waiting_sleep";row.waitedSleep=true}
                call->{row.state="waiting_call"}
                key(row) in desktop && !(row.state in setOf("silenced","between_rings") && row.nextAt>now)->{
                    row.state="waiting_pc";row.nextAt=0
                }
                row.state in setOf("waiting_sleep","waiting_call","waiting_pc")->row.state="queued"
            }
        }
        // The silent handoff is for somebody closing alerts at the screen, not for the end of a call or the night.
        if(sleep || call){handoffSilenced=false;return null}
        val pending=rows.filter {live(it) && it.state!="waiting_pc" && (it.state!="snoozed" || it.nextAt<=now)}
        var current=pending.find {key(it)==active}
        if(current==null) {
            val ready=pending.sortedBy {it.queuedAt}
            // A durable cycle owner precedes queued work, including after process death.
            current=ready.firstOrNull {it.state in setOf("ringing","silenced","between_rings")} ?: ready.firstOrNull()
            if(current==null){active=null;position=0;total=0;handoffSilenced=false;return null}
            if(active!=key(current) || position==0)position++
            active=key(current);total=maxOf(total,position+ready.size-1)
            if(handoffSilenced){current.state="silenced";current.nextAt=now+REPEAT;handoffSilenced=false}
            else if(current.state !in setOf("ringing","silenced","between_rings")){current.state="ringing";current.nextAt=now+RING}
        }
        if(current.state=="queued"){current.state="ringing";current.nextAt=now+RING}
        if(current.state=="ringing" && now>=current.nextAt){current.state=if(visible)"silenced" else "between_rings";current.nextAt+=REPEAT}
        if(current.state in setOf("silenced","between_rings","snoozed") && now>=current.nextAt){current.state="ringing";current.nextAt=now+RING}
        for(row in pending)if(key(row)!=active)row.state="queued"
        total=position+pending.size-1
        return current
    }
    fun silence(row:AgentAlert,now:Long,visible:Boolean,covered:Boolean=false) {
        if(covered)return
        if(row.state=="ringing"){row.state=if(visible)"silenced" else "between_rings";row.nextAt=now+REPEAT}
        else if(!visible && row.state=="silenced")row.state="between_rings"
    }
    fun choose(row:AgentAlert,state:String,now:Long,minutes:Int=0) {
        if(!live(row) && row.state!="calendar")return
        require(state in setOf("snoozed","calendar","done","withdrawn"))
        row.state=state;row.nextAt=if(state=="snoozed")now+minutes*60_000L else 0
        if(state=="snoozed")row.queuedAt=row.nextAt
        if(key(row)==active){active=null;handoffSilenced=state!="withdrawn"}
    }
    companion object {const val RING=60_000L;const val REPEAT=300_000L}
}
internal fun alertCalendarDay(today:LocalDate,time:LocalTime,due:String?):LocalDate =
    if(time.hour>=21 && due!=today.toString())today.plusDays(1) else today
internal fun inSleepWindow(time:LocalTime,start:Int,end:Int):Boolean {
    val minute=time.hour*60+time.minute
    return if(start==end)false else if(start<end)minute in start until end else minute>=start || minute<end
}

/** Normal audio mode must stay normal for a full three seconds after a call. */
internal class AgentCallGate {
    private var hadCall=false
    private var normalSince:Long?=null
    fun waiting(inCall:Boolean,now:Long):Boolean {
        if(inCall){hadCall=true;normalSince=null;return true}
        if(!hadCall)return false
        if(normalSince==null)normalSince=now
        if(now-requireNotNull(normalSince)<3000)return true
        hadCall=false;normalSince=null;return false
    }
}

/** Only an explicit Later choice is an outcome; touching the surface keeps --wait pending. */
internal fun agentAlertReportedState(state:String)=if(state in setOf("silenced","between_rings","waiting_pc"))"queued" else state

/** Explicit local rehearsal: no DAO, sleep/call gates, Calendar or repeat scheduling. */
internal class AgentAlertTestSession {
    var row:AgentAlert?=null;private set
    fun start(alert:AgentAlert,now:Long){row=alert.apply {state="ringing";nextAt=now+AgentAlertMachine.RING}}
    fun tick(now:Long){if(row?.state=="ringing" && now>=requireNotNull(row).nextAt)silence()}
    fun silence(){row?.takeIf {it.state=="ringing"}?.apply {state="silenced";nextAt=0}}
    fun finish(){row?.apply {state="done";nextAt=0}}
    fun clear(){row=null}
}
