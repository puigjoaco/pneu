package io.github.stantonmatt.pneu.features

import android.app.TimePickerDialog
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import io.github.stantonmatt.pneu.*
import io.github.stantonmatt.pneu.R
import io.github.stantonmatt.pneu.ui.PneuCard

@Composable internal fun AgentAlertSettings() {
    val context=LocalContext.current;val resources=LocalResources.current;val gate=context.graph.agentAlerts.sleep;val p=gate.settings
    var revision by remember {mutableIntStateOf(0)}
    var countdown by remember {mutableIntStateOf(0)}
    LaunchedEffect(countdown){if(countdown>0){kotlinx.coroutines.delay(1000);countdown--}}
    fun change(key:String,value:Boolean){p.edit().putBoolean(key,value).apply();revision++;context.graph.agentAlerts.refresh()}
    fun time(key:String,default:Int){val value=p.getInt(key,default);TimePickerDialog(context,{_,hour,minute->p.edit().putInt(key,hour*60+minute).apply();revision++;context.graph.agentAlerts.refresh()},value/60,value%60,true).show()}
    @Suppress("UNUSED_EXPRESSION")
    revision
    Header(resources.getString(R.string.pref_agent_alerts))
    PneuCard {
        ToggleRow(resources.getString(R.string.pref_morning_summary),p.getBoolean("morning_summary",false),divider=false){change("morning_summary",it)}
        ToggleRow(resources.getString(R.string.pref_agent_sleep),p.getBoolean("sleep_window",false)){change("sleep_window",it)}
        if(p.getBoolean("sleep_window",false)) {
            for((key,label,default) in listOf(Triple("sleep_start",R.string.pref_agent_sleep_start,1380),Triple("sleep_end",R.string.pref_agent_sleep_end,480)))SettingRow(resources.getString(label),"%02d:%02d".format(p.getInt(key,default)/60,p.getInt(key,default)%60)){time(key,default)}
        }
        SettingRow(if(countdown>0)resources.getString(R.string.pref_test_alert_countdown,countdown)else resources.getString(R.string.pref_test_alert)){if(countdown==0){countdown=5;context.graph.agentAlerts.test()}}
    }
}
