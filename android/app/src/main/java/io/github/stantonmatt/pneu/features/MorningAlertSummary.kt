package io.github.stantonmatt.pneu.features

import android.app.*
import android.content.*
import androidx.core.app.NotificationCompat
import io.github.stantonmatt.pneu.*
import io.github.stantonmatt.pneu.R
import io.github.stantonmatt.pneu.data.AgentAlert

/** A single quiet digest; it does not postpone pending alerts. */
internal object MorningAlertSummary {
    fun show(context:Context,rows:List<AgentAlert>) {
        if(!SleepGate(context).settings.getBoolean("morning_summary",false))return
        val waited=rows.filter {it.waitedSleep};if(waited.isEmpty())return
        val lines=waited.take(5).map {row->alertHeader(row)+"\n"+context.getString(when(row.state){"done"->R.string.agent_alert_state_done;"withdrawn","expired"->R.string.agent_alert_state_withdrawn;else->R.string.agent_alert_state_pending})+" · "+alertLines(row).substringBefore('\n')}.toMutableList()
        if(waited.size>5)lines.add(context.getString(R.string.agent_alert_summary_more,waited.size-5))
        val open=PendingIntent.getActivity(context,93,Intent(context,AgentAlertHistoryActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        context.getSystemService(NotificationManager::class.java).notify(93,NotificationCompat.Builder(context,"agent_alert_summary").setSmallIcon(R.drawable.ic_agent_alert)
            .setContentTitle(context.resources.getQuantityString(R.plurals.agent_alert_summary_title,waited.size,waited.size)).setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")))
            .setContentIntent(open).setSilent(true).setAutoCancel(false).build())
    }
}
