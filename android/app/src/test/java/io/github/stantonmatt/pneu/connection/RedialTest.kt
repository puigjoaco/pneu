package io.github.stantonmatt.pneu.connection

import android.app.AlarmManager
import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import androidx.datastore.preferences.core.*
import io.github.stantonmatt.pneu.AppGraph
import io.github.stantonmatt.pneu.data.*
import io.github.stantonmatt.pneu.data.Preferences
import io.github.stantonmatt.pneu.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration

/** The dial loop against a computer that never answers. Robolectric has no Android
 * Keystore, so every dial fails at once and leaves one log line. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class)
class RedialTest {
    private val context=RuntimeEnvironment.getApplication()
    private val alarms=shadowOf(context.getSystemService(AlarmManager::class.java))
    private lateinit var manager:ConnectionManager
    private fun dials()=ShadowLog.getLogsForTag("PneuConnection").size
    private suspend fun until(what:String,condition:()->Boolean)=
        assertNotNull(what,withTimeoutOrNull(8000) {while(!condition())delay(10);true})
    private fun unreachable(online:Boolean=true,body:suspend CoroutineScope.(ConnectivityManager)->Unit)=runBlocking<Unit>(Dispatchers.IO) {
        val owner=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val file=File(context.cacheDir,"redial-${randomId()}.preferences_pb")
        val prefs=Preferences(context,PreferenceDataStoreFactory.create(scope=owner) {file})
        val graph=AppGraph(context,prefs,CoroutineScope(SupervisorJob()+StandardTestDispatcher()))
        val network=context.getSystemService(ConnectivityManager::class.java)
        val peer=Peer("PC","b".repeat(64),"b".repeat(32),listOf(Endpoint("100.64.0.1",1)),generation=7)
        manager=ConnectionManager(graph,peer.pin)
        try {
            prefs.edit {p->
                p[stringPreferencesKey("deviceId")]="a".repeat(32);p[booleanPreferencesKey("wifi")]=false
                PeerRegistry.write(p,listOf(peer))
            }
            shadowOf(network).setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_WIFI,0,true,true))
            shadowOf(network).setNetworkCapabilities(requireNotNull(network.activeNetwork),route())
            shadowOf(network).setDefaultNetworkActive(online)
            graph.initialized.complete(Unit)
            ShadowLog.clear()
            manager.start(owner);if(online)until("No dial") {dials()>0}
            body(network)
        } finally {
            manager.stop();manager.awaitStopped();graph.scope.cancel();graph.database.close()
            owner.coroutineContext[Job]!!.cancelAndJoin();context.deleteDatabase("outgoing.db");file.delete()
        }
    }
    private fun route(vararg extra:Int,bandwidth:Int=1000)=NetworkCapabilities().also {caps->
        shadowOf(caps).setLinkDownstreamBandwidthKbps(bandwidth)
        for(capability in extra.toList()+NetworkCapabilities.NET_CAPABILITY_NOT_METERED)shadowOf(caps).addCapability(capability)
    }
    private fun fire(type:Int) {requireNotNull(alarms.scheduledAlarms.first {it.type==type}.onAlarmListener).onAlarm()}
    private fun armed():List<Pair<Int,Long>> {
        val now=android.os.SystemClock.elapsedRealtime()
        return alarms.scheduledAlarms.map {it.type to it.triggerAtTime-now}.sortedBy {it.second}
    }
    /** Alarms armed during a one-minute wait and, once an outside kick ends it, during the dial. */
    private suspend fun waitAndDial(redial:RedialAlarm,count:Int)=coroutineScope {
        val kick=Channel<Unit>(Channel.CONFLATED);val waiting=async {redial.wait(60_000,kick)}
        until("Expected $count alarms") {armed().size==count}
        val during=armed();kick.trySend(Unit);assertTrue(waiting.await());during to armed()
    }
    @Test fun aComputerThatStaysOffStopsWakingThePhoneButNeverForGood()=runBlocking<Unit>(Dispatchers.IO) {
        val waking=AlarmManager.ELAPSED_REALTIME_WAKEUP
        val redial=RedialAlarm(context);redial.expect(RedialAlarm.RECENT)
        assertEquals(listOf(waking to 60_000L) to listOf(waking to RedialAlarm.SWEEP),waitAndDial(redial,1))
        ShadowSystemClock.advanceBy(Duration.ofMillis(RedialAlarm.RECENT))
        assertEquals(listOf(AlarmManager.ELAPSED_REALTIME to 60_000L,waking to RedialAlarm.RARELY) to listOf(waking to RedialAlarm.RARELY),waitAndDial(redial,2))
        assertTrue("A dial after a network change may not fall asleep",ShadowPowerManager.getLatestWakeLock().isHeld)
        redial.linked();assertEquals(emptyList<Any>(),armed())
    }
    @Test fun anAlarmHoldsTheProcessorUntilTheNextAlarmIsArmed()=runBlocking<Unit>(Dispatchers.IO) {
        val redial=RedialAlarm(context);redial.expect(RedialAlarm.RECENT)
        val waiting=async {redial.wait(60_000,Channel())}
        until("Not armed") {alarms.scheduledAlarms.isNotEmpty()};fire(AlarmManager.ELAPSED_REALTIME_WAKEUP)
        assertFalse("An alarm is not a reason to start the backoff again",waiting.await())
        val lock=ShadowPowerManager.getLatestWakeLock();assertTrue(lock.isHeld)
        // The alarm that rings during a dial must not end the wait that follows it.
        fire(AlarmManager.ELAPSED_REALTIME_WAKEUP)
        val next=launch {redial.wait(60_000,Channel())}
        until("The processor was not released") {!lock.isHeld};assertEquals(1,armed().size)
        delay(200);assertTrue(next.isActive)
        next.cancelAndJoin();redial.linked()
        assertTrue("Whatever the computer was holding may still be on its way",lock.isHeld)
        redial.stop();assertEquals(emptyList<Any>(),armed());assertFalse(lock.isHeld)
    }
    // Without a network the loop never gets to a wait, so only the start can have armed it.
    @Test fun theFirstDialCannotFallAsleepForGood()=unreachable(online=false) {
        until("Nothing would wake a phone that falls asleep before the first wait") {armed().any {it.first==AlarmManager.ELAPSED_REALTIME_WAKEUP}}
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
    }
    @Test fun theDialThatFindsANetworkByItselfCannotEither()=unreachable(online=false) {network->
        until("Never offline") {manager.state.value.status=="No network"}
        // Without the callback nothing announces the network; the pass that finds it is on its own.
        network.unregisterNetworkCallback(shadowOf(network).networkCallbacks.single())
        // By then the alarm and the lock of the start are gone.
        context.getSystemService(AlarmManager::class.java).cancel(requireNotNull(alarms.scheduledAlarms.single().onAlarmListener))
        val lock=ShadowPowerManager.getLatestWakeLock();lock.release();val held=shadowOf(lock).timesHeld
        shadowOf(network).setDefaultNetworkActive(true)
        until("No dial") {dials()>0};assertTrue("The processor was free to sleep during the dial",shadowOf(lock).timesHeld>held)
    }
    @Test fun aWaitingPhoneHasAnAlarmForTheNextDial()=unreachable {
        until("Nothing would wake a sleeping phone to redial") {armed().any {it.first==AlarmManager.ELAPSED_REALTIME_WAKEUP && it.second<RedialAlarm.SWEEP}}
    }
    @Test fun signalUpdatesDoNotRestartTheWait()=unreachable {network->
        val callback=shadowOf(network).networkCallbacks.single()
        val active=requireNotNull(network.activeNetwork)
        assertEquals(RoutePolicy.route(active,route()),RoutePolicy.route(active,route(bandwidth=2000)))
        assertNotEquals(RoutePolicy.route(active,route()),RoutePolicy.route(active,route(NetworkCapabilities.NET_CAPABILITY_VALIDATED)))
        val before=dials()
        for(step in 1..40) {callback.onCapabilitiesChanged(active,route(bandwidth=1000+step));delay(50)}
        assertTrue("${dials()-before} dials during 40 signal updates",dials()-before<=5)
    }
}
