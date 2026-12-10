package io.github.stantonmatt.pneu.features

import android.app.*
import android.content.*
import io.github.stantonmatt.pneu.*
import kotlinx.coroutines.launch
import java.time.*

/** Re-arms durable deadlines across CPU idle and process death. */
internal class AgentAlertWake(private val context:Context) {
    private val alarms=context.getSystemService(AlarmManager::class.java)
    private val pending=PendingIntent.getBroadcast(context,94,Intent(context,AgentAlertWakeReceiver::class.java),PendingIntent.FLAG_IMMUTABLE)
    private var armed=0L
    fun schedule(time:Long?) {
        val next=time ?: 0
        if(next==armed)return
        alarms.cancel(pending);armed=next
        if(next==0L)return
        if(alarms.canScheduleExactAlarms())alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,next,pending)
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,next,pending)
    }
    companion object {
        fun nextWindowBoundary(gate:SleepGate):Long? {
            if(!gate.settings.getBoolean("sleep_window",false))return null
            val now=ZonedDateTime.now()
            return listOf(gate.settings.getInt("sleep_start",1380),gate.settings.getInt("sleep_end",480)).map {minute->
                var next=now.toLocalDate().atTime(minute/60,minute%60).atZone(now.zone)
                if(!next.isAfter(now))next=next.plusDays(1)
                next.toInstant().toEpochMilli()
            }.minOrNull()
        }
    }
}
class AgentAlertWakeReceiver:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        val completion=goAsync()
        runCatching {PneuService.start(context)}
        context.graph.scope.launch {try {context.graph.agentAlerts.refreshNow()}finally{completion.finish()}}
    }
}
