package io.github.stantonmatt.pneu.features

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.stantonmatt.pneu.graph
import java.time.LocalDateTime

/** A scheduled night ends on user presence. DND is independent of sleep. */
class SleepGate(context:Context) {
    val settings=context.getSharedPreferences("agent-alert-settings",Context.MODE_PRIVATE)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)

    // Reconciled on unlock and by the existing queue loop. This also handles
    // a phone already in use when the scheduled window ends.
    fun asleep(now: LocalDateTime = LocalDateTime.now()): Boolean {
        if (settings.getBoolean("sleep_signal", false)) return true
        if (!settings.getBoolean("sleep_window", false)) return false
        val start = settings.getInt("sleep_start", 23 * 60)
        val end = settings.getInt("sleep_end", 8 * 60)
        if (start == end) return false
        if (inSleepWindow(now.toLocalTime(), start, end)) return true

        // A daytime sleep window leaves a single waking period across midnight.
        val day = now.toLocalDate().toEpochDay()
        val minute = now.hour * 60 + now.minute
        val cycle = (if (minute < end) day - 1 else day) * 1440 + end
        if (settings.getLong("awake_cycle", -1) == cycle) return false
        if (!power.isInteractive || keyguard.isKeyguardLocked || keyguard.isDeviceLocked) return true
        settings.edit().putLong("awake_cycle", cycle).apply()
        return false
    }

    fun signal(value:Boolean){check(settings.edit().putBoolean("sleep_signal",value).commit())}
}
/** Android protects this exported entry point with BIND_QUICK_SETTINGS_TILE. */
class AgentSleepTile:TileService() {
    override fun onStartListening(){super.onStartListening();refresh()}
    override fun onClick(){super.onClick();val gate=graph.agentAlerts.sleep;gate.signal(!gate.settings.getBoolean("sleep_signal",false));graph.agentAlerts.refresh();refresh()}
    private fun refresh(){qsTile?.apply {state=if(graph.agentAlerts.sleep.settings.getBoolean("sleep_signal",false))Tile.STATE_ACTIVE else Tile.STATE_INACTIVE;updateTile()}}
}
