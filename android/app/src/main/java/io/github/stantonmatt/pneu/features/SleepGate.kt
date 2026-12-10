package io.github.stantonmatt.pneu.features

import android.content.Context
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.stantonmatt.pneu.graph
import java.time.LocalTime

/** Explicit sleep only. DND is intentionally not an input. Swap this adapter independently. */
class SleepGate(context:Context) {
    val settings=context.getSharedPreferences("agent-alert-settings",Context.MODE_PRIVATE)
    fun asleep(now:LocalTime=LocalTime.now())=settings.getBoolean("sleep_signal",false) ||
        settings.getBoolean("sleep_window",false) && inSleepWindow(now,settings.getInt("sleep_start",23*60),settings.getInt("sleep_end",8*60))
    fun signal(value:Boolean){check(settings.edit().putBoolean("sleep_signal",value).commit())}
}
/** Android protects this exported entry point with BIND_QUICK_SETTINGS_TILE. */
class AgentSleepTile:TileService() {
    override fun onStartListening(){super.onStartListening();refresh()}
    override fun onClick(){super.onClick();val gate=graph.agentAlerts.sleep;gate.signal(!gate.settings.getBoolean("sleep_signal",false));graph.agentAlerts.refresh();refresh()}
    private fun refresh(){qsTile?.apply {state=if(graph.agentAlerts.sleep.settings.getBoolean("sleep_signal",false))Tile.STATE_ACTIVE else Tile.STATE_INACTIVE;updateTile()}}
}
