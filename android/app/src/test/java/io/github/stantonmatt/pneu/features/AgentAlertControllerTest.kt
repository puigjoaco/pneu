package io.github.stantonmatt.pneu.features

import android.app.Application
import android.app.KeyguardManager
import android.os.PowerManager
import org.robolectric.Shadows.shadowOf
import java.time.LocalDateTime
import android.content.*
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CalendarContract.Events as E
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.stantonmatt.pneu.AppGraph
import io.github.stantonmatt.pneu.data.*
import io.github.stantonmatt.pneu.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class,manifest=Config.NONE)
class AgentAlertControllerTest {
    private class Calendar:ContentProvider() {
        var denied=false
        var event:ContentValues?=null
        override fun onCreate()=true
        override fun getType(uri:Uri)="vnd.android.cursor.item/event"
        override fun query(uri:Uri,projection:Array<out String>?,selection:String?,args:Array<out String>?,order:String?):android.database.Cursor {
            if(denied)throw SecurityException("Permission revoked")
            val columns=projection ?: arrayOf(E._ID)
            return MatrixCursor(columns).apply {event?.let {value->addRow(columns.map {if(it==E._ID)1L else value.get(it)}.toTypedArray())}}
        }
        override fun insert(uri:Uri,values:ContentValues?):Uri {if(denied)throw SecurityException();event=ContentValues(values);return ContentUris.withAppendedId(uri,1)}
        override fun update(uri:Uri,values:ContentValues?,s:String?,a:Array<out String>?):Int {if(denied)throw SecurityException();event=ContentValues(values);return 1}
        override fun delete(uri:Uri,s:String?,a:Array<out String>?):Int {if(denied)throw SecurityException();event=null;return 1}
    }
    private suspend fun fixture(body:suspend (AppGraph,Calendar)->Unit) {
        val c=RuntimeEnvironment.getApplication();c.deleteDatabase("outgoing.db")
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val file=File(c.cacheDir,"alert-${randomId()}.preferences_pb")
        val preferences=Preferences(c,PreferenceDataStoreFactory.create(scope=scope){file})
        val app=AppGraph(c,preferences,CoroutineScope(SupervisorJob()+StandardTestDispatcher()))
        val provider=Calendar();provider.attachInfo(c,android.content.pm.ProviderInfo().apply {authority="com.android.calendar"})
        ShadowContentResolver.registerProviderInternal("com.android.calendar",provider)
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {body(app,provider)}finally {Dispatchers.resetMain();app.scope.cancel();app.database.close();scope.cancel();c.deleteDatabase("outgoing.db");file.delete()}
    }
    private fun payload(id:String,created:Long,op:String="show")=json("id" to id,"created" to created,"expiry" to created+43_200_000,"project" to "Test","line1" to "Test only","op" to op)
    @Test fun sleepEndsOnlyAfterUnlockAndStaysOverAcrossRelockAndRestart() {
        val context = RuntimeEnvironment.getApplication()
        val gate = SleepGate(context)
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        val power = shadowOf(context.getSystemService(PowerManager::class.java))
        gate.settings.edit().putBoolean("sleep_window", true)
            .putInt("sleep_start", 23 * 60).putInt("sleep_end", 9 * 60).apply()
        val end = LocalDateTime.of(2026, 4, 3, 9, 0)
        power.turnScreenOn(true)
        assertTrue(gate.asleep(end.minusMinutes(15)))
        keyguard.setKeyguardLocked(true)
        assertTrue(gate.asleep(end))
        assertTrue(gate.asleep(end.plusHours(2)))
        keyguard.setKeyguardLocked(false)
        power.turnScreenOn(false)
        assertTrue(gate.asleep(end.plusHours(2)))
        power.turnScreenOn(true)
        assertFalse(gate.asleep(end.plusHours(2)))
        keyguard.setKeyguardLocked(true)
        val restarted = SleepGate(context)
        assertFalse(restarted.asleep(end.plusHours(3)))
        assertTrue(restarted.asleep(end.plusHours(14)))
        assertTrue(restarted.asleep(end.plusDays(1).plusHours(1)))
        gate.settings.edit().putBoolean("sleep_window", false).apply()
        assertFalse(restarted.asleep(end.plusDays(1)))
    }

    @Test fun phoneInUseAtTheScheduledEndNeedsNoSecondUnlock() {
        val context = RuntimeEnvironment.getApplication()
        val gate = SleepGate(context)
        gate.settings.edit().putBoolean("sleep_window", true)
            .putInt("sleep_start", 23 * 60).putInt("sleep_end", 9 * 60).apply()
        val end = LocalDateTime.of(2026, 4, 3, 9, 0)
        shadowOf(context.getSystemService(PowerManager::class.java)).turnScreenOn(true)
        assertTrue(gate.asleep(end.minusMinutes(5)))
        assertFalse(gate.asleep(end))
    }

    @Test fun daytimeSleepHoldsNewAlertsAndKeepsTheSameWakeCycleAcrossMidnight() {
        val context = RuntimeEnvironment.getApplication()
        val gate = SleepGate(context)
        gate.settings.edit().putBoolean("sleep_window", true)
            .putInt("sleep_start", 13 * 60).putInt("sleep_end", 15 * 60).apply()
        val end = LocalDateTime.of(2026, 4, 3, 15, 0)
        val alert = AgentAlert().apply { id = "late"; peerId = "pc"; expiry = 1234567 }
        val machine = AgentAlertMachine()
        val rows = listOf(alert)
        val power = shadowOf(context.getSystemService(PowerManager::class.java))
        power.turnScreenOn(false)
        assertNull(machine.reconcile(rows, 1000, gate.asleep(end.plusHours(3)), false))
        assertEquals("waiting_sleep", alert.state)
        power.turnScreenOn(true)
        assertSame(alert, machine.reconcile(rows, 2000, gate.asleep(end.plusHours(4)), false))
        assertEquals("ringing", alert.state)
        power.turnScreenOn(false)
        assertFalse(gate.asleep(end.plusHours(10)))
        assertTrue(gate.asleep(end.plusDays(1)))
    }

    @Test fun offlineDoneThenUpdateAndWithdrawalRetainOutcomeAndAcknowledgeHighestRevision()=runBlocking<Unit>(Dispatchers.IO) {fixture {app,_->
        val now=System.currentTimeMillis();val id="01".repeat(16);val original=payload(id,now)
        app.database.agentAlerts().save(AgentAlert().apply {peerId="pc";this.id=id;payload=original.toString();state="done";expiry=now+43_200_000;finishedAt=now;stateSeq=1})
        val updated=app.agentAlerts.receive("pc","PC",payload(id,now+1))
        assertEquals("done",updated.state);assertEquals(original.toString(),updated.payload)
        assertEquals(now+1,app.agentAlerts.wireState(updated)["created"].asLong)
        val recovered=AgentAlerts(app.context,app)
        val withdrawn=recovered.receive("pc","PC",payload(id,now+2,"withdraw"))
        assertEquals("done",withdrawn.state);assertEquals(now+2,recovered.wireState(withdrawn)["created"].asLong)
        assertTrue(withdrawn.stateSeq>updated.stateSeq)
        assertEquals(now+2,recovered.receive("pc","PC",original).observedRevision)
    }}
    @Test fun undoRetainsHighestObservedRevisionWhenAnUpdateArrivesDuringDone()=runBlocking<Unit>(Dispatchers.IO) {fixture {app,_->
        val now=System.currentTimeMillis();val id="03".repeat(16)
        val original=AgentAlert().apply {peerId="pc";this.id=id;payload=payload(id,now).toString();observedRevision=now;state="silenced";nextAt=now+300000;expiry=now+43_200_000}
        app.database.agentAlerts().save(original)
        assertTrue(app.agentAlerts.choose(original,"done"))
        val done=app.agentAlerts.receive("pc","PC",payload(id,now+1))
        app.agentAlerts.undoDone(original,Long.MAX_VALUE)
        val restored=requireNotNull(app.agentAlerts.currentWireState("pc",id))
        assertEquals(now+1,restored["created"].asLong)
        assertTrue(restored["seq"].asLong>done.stateSeq)
        assertEquals("queued",restored["state"].asString)
    }}
    @Test fun calendarPermissionUiUsesCurrentRowAndDeniedUpdateRetriesAfterRestart()=runBlocking<Unit>(Dispatchers.IO) {fixture {app,provider->
        val now=System.currentTimeMillis();val id="02".repeat(16)
        val stale=AgentAlert().apply {peerId="pc";this.id=id;payload=payload(id,now).toString();state="silenced";nextAt=now+300000;expiry=now+43_200_000}
        app.database.agentAlerts().save(com.google.gson.Gson().fromJson(com.google.gson.Gson().toJson(stale),AgentAlert::class.java).apply {state="between_rings"})
        assertTrue(app.agentAlerts.choose(stale,"calendar",calendarId=1))
        assertEquals(1,provider.event?.getAsInteger(E.ALL_DAY))
        provider.denied=true
        val update=payload(id,now+1).apply {addProperty("line1","Updated test")}
        val pending=app.agentAlerts.receive("pc","PC",update)
        assertTrue(pending.calendarPending)
        provider.denied=false
        AgentAlerts(app.context,app).refreshNow()
        assertFalse(app.database.agentAlerts().find("pc",id).calendarPending)
        assertTrue(provider.event?.getAsString(E.DESCRIPTION)?.contains("Updated test")==true)
        app.database.agentAlerts().save(app.database.agentAlerts().find("pc",id).apply {state="done"})
        assertFalse(app.agentAlerts.choose(stale,"calendar",calendarId=1))
    }}
}
