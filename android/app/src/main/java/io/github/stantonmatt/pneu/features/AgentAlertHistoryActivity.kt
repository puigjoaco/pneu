package io.github.stantonmatt.pneu.features

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.stantonmatt.pneu.*
import io.github.stantonmatt.pneu.R
import io.github.stantonmatt.pneu.ui.*
import java.time.*
import android.os.SystemClock
import kotlinx.coroutines.launch

class AgentAlertHistoryActivity:ComponentActivity() {
    override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState);setContent {PneuTheme {History()}}}
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable private fun History() {
        val rows by graph.agentAlerts.records.collectAsState();val c=LocalPneuColors.current
        val snackbar=remember {SnackbarHostState()};val scope=rememberCoroutineScope()
        Scaffold(containerColor=c.bg,snackbarHost={SnackbarHost(snackbar)},topBar={TopAppBar(title={Text(getString(R.string.agent_alerts_title))},navigationIcon={NavIcon {finish()}})}) {padding->
            Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal=16.dp)) {
                if(rows.isEmpty())Text(getString(R.string.agent_alerts_empty),Modifier.padding(24.dp))
                val pending=rows.filter {it.state !in setOf("done","withdrawn","expired")}
                val groups=linkedMapOf<String,List<io.github.stantonmatt.pneu.data.AgentAlert>>()
                if(pending.isNotEmpty())groups[getString(R.string.agent_alerts_pending)]=pending
                rows.filter {it !in pending}.sortedByDescending {it.receivedAt}.groupBy {Instant.ofEpochMilli(it.receivedAt).atZone(ZoneId.systemDefault()).toLocalDate()}.forEach {(day,items)->groups[if(day==LocalDate.now())getString(R.string.agent_alerts_today) else if(day==LocalDate.now().minusDays(1))getString(R.string.time_yesterday) else day.toString()]=items}
                for((label,items) in groups){Header(label);PneuCard {for(row in items) {
                    Column(Modifier.fillMaxWidth().clickable {startActivity(Intent(this@AgentAlertHistoryActivity,AgentAlertActivity::class.java).putExtra("peer",row.peerId).putExtra("id",row.id).putExtra("history",true))}.padding(16.dp)) {
                        Text((when(row.state){"done"->"✓ ";"withdrawn","expired"->"⊖ ";else->"✦ "})+alertHeader(row),style=PneuType.body,color=if(row.state in setOf("done","withdrawn","expired"))c.text2 else c.text)
                        Text(alertLines(row),style=PneuType.body,color=c.text)
                        Text(when(row.state){"calendar"->getString(R.string.agent_alert_in_calendar);"snoozed","between_rings","silenced"->getString(R.string.agent_alert_rings_at,alertTime(row.nextAt));"done"->getString(R.string.agent_alert_state_done);"withdrawn","expired"->getString(R.string.agent_alert_state_withdrawn);else->getString(R.string.agent_alert_state_pending)},style=PneuType.caption,color=c.text2)
                        if(row.state !in setOf("done","withdrawn","expired"))TextButton(onClick={scope.launch {
                            val deadline=SystemClock.elapsedRealtime()+4000
                            graph.agentAlerts.choose(row,"done")
                            if(snackbar.showSnackbar(getString(R.string.agent_alert_done_snack),getString(R.string.action_undo),duration=SnackbarDuration.Short)==SnackbarResult.ActionPerformed)graph.agentAlerts.undoDone(row,deadline)
                        }}){Text(getString(R.string.agent_alert_done))}
                    }
                }}}
            }
        }
    }
}
