package io.github.stantonmatt.pneu.connection

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import androidx.datastore.preferences.core.*
import io.github.stantonmatt.pneu.AppGraph
import io.github.stantonmatt.pneu.data.*
import io.github.stantonmatt.pneu.data.Preferences
import io.github.stantonmatt.pneu.features.SmsReceiveCapabilities
import io.github.stantonmatt.pneu.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkInfo
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class)
class PhoneComputerEmissionTest {
    private class Wire:Socket() {
        val entered=CountDownLatch(1)
        val release=CountDownLatch(1)
        val bytes=ByteArrayOutputStream()
        var stalled=false
        var stallBeforeBytes=false
        private val output=object:OutputStream() {
            override fun write(value:Int) {
                if(stalled) {entered.countDown();check(release.await(10,TimeUnit.SECONDS)) {"Writer not released"}}
                bytes.write(value)
            }
            override fun write(b:ByteArray,off:Int,len:Int) {
                if(stalled) {entered.countDown();check(release.await(10,TimeUnit.SECONDS)) {"Writer not released"}}
                bytes.write(b,off,len)
            }
        }
        override fun getOutputStream():OutputStream {
            if(stallBeforeBytes) {entered.countDown();check(release.await(10,TimeUnit.SECONDS)) {"Socket not released"}}
            return output
        }
    }
    private fun ConnectionManager.field(name:String,value:Any?) {
        ConnectionManager::class.java.getDeclaredField(name).apply {isAccessible=true}.set(this,value)
    }
    private suspend fun ConnectionManager.sendPhone(frame:Frame.Control,binding:DeliveryBinding):Boolean=
        sendPhoneState(binding,frame)
    private suspend fun fixture(body:suspend (AppGraph,ConnectionManager,DeliveryBinding,Wire)->Unit) {
        val context=RuntimeEnvironment.getApplication()
        val owner=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val file=File(context.cacheDir,"phone-emission-${randomId()}.preferences_pb")
        val prefs=Preferences(context,PreferenceDataStoreFactory.create(scope=owner) {file})
        val graph=AppGraph(context,prefs,CoroutineScope(SupervisorJob()+StandardTestDispatcher()))
        val wire=Wire()
        try {
            val peer=Peer("PC","b".repeat(64),"b".repeat(32),emptyList(),generation=7)
            prefs.edit {p->p[stringPreferencesKey("deviceId")]="a".repeat(32);PeerRegistry.write(p,listOf(peer))}
            val cm=context.getSystemService(ConnectivityManager::class.java)
            shadowOf(cm).setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_WIFI,0,true,true))
            val capabilities=NetworkCapabilities()
            shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            shadowOf(cm).setNetworkCapabilities(requireNotNull(cm.activeNetwork),capabilities)
            val connection=ConnectionManager(graph,peer.pin)
            val binding=requireNotNull(DeliveryBinding.from(prefs.read()))
            connection.field("socket",wire);connection.field("ready",true)
            connection.field("admissionSession","session");connection.field("authenticatedBinding",binding)
            connection.field("capabilities",setOf("mesh",CAP_BATTERY,CAP_RING,CAP_ALERT))
            connection.field("activeEndpoint",Endpoint("127.0.0.1",1234))
            body(graph,connection,binding.copy(sessionId="session"),wire)
        } finally {
            wire.release.countDown();wire.close();graph.scope.cancel();graph.database.close()
            owner.coroutineContext[Job]!!.cancelAndJoin();context.deleteDatabase("outgoing.db");file.delete()
        }
    }
    private suspend fun stalledWriter(type:Type)=fixture {app,connection,binding,wire->
        coroutineScope {
            wire.stalled=true
            val frame=if(type==Type.BATTERY_STATE)Frame.Control(type,json("level" to 42,"charging" to false))
                else Frame.Control(type,json("ringing" to false))
            val writer=async(Dispatchers.IO) {connection.sendPhone(frame,binding)}
            try {
                assertTrue("Frame must reach blocking socket I/O",wire.entered.await(5,TimeUnit.SECONDS))
                withTimeout(1500) {
                    app.preferences.toggle("paused",true)
                    app.preferences.toggle("showBatteryLevel",false)
                    app.preferences.toggle("allowRinging",false)
                    app.withBindingLifecycle {assertTrue(app.preferences.read().paused)}
                }
                assertFalse("Privacy controls must finish while the writer is stalled",writer.isCompleted)
                val current=app.preferences.read()
                assertTrue(current.paused);assertFalse(current.showBatteryLevel);assertFalse(current.allowRinging)
            } finally {wire.release.countDown()}
            assertTrue(writer.await())
        }
    }
    @Test fun delayedAlertSnapshotsAreRebuiltFromDurableState()=runBlocking(Dispatchers.IO) {
        fixture {app,connection,binding,wire->
            val row=io.github.stantonmatt.pneu.data.AgentAlert().apply {
                id="01".repeat(16);peerId=binding.pcId;state="done";stateSeq=2
                observedRevision=1000;payload=json("created" to 1000).toString()
            }
            app.database.agentAlerts().save(row)
            val stale=Frame.Control(Type.ALERT_STATE,json("id" to row.id,"created" to 1000,"seq" to 1,"state" to "ringing"))
            assertTrue(connection.sendPhone(stale,binding))
            val sent=Protocol.read(wire.bytes.toByteArray().inputStream()) as Frame.Control
            assertEquals("done",sent.body["state"].asString);assertEquals(2,sent.body["seq"].asInt)
        }
    }
    @Test fun stalledBatteryWriteDoesNotBlockPrivacyControls()=runBlocking(Dispatchers.IO) {stalledWriter(Type.BATTERY_STATE)}
    @Test fun stalledRingWriteDoesNotBlockPrivacyControls()=runBlocking(Dispatchers.IO) {stalledWriter(Type.RING_STATE)}

    @Test fun batteryWaitingForWriterUsesCurrentPolicy()=runBlocking(Dispatchers.IO) {
        fixture {app,connection,binding,wire->
            coroutineScope {
                val queued=CompletableDeferred<Deferred<Boolean>>()
                connection.withWriteLockForTest {
                    queued.complete(async(start=CoroutineStart.UNDISPATCHED) {
                        connection.sendPhone(Frame.Control(Type.BATTERY_STATE,json("level" to 42,"charging" to false)),binding)
                    })
                    app.preferences.toggle("showBatteryLevel",false)
                }
                assertTrue(queued.await().await())
                val sent=Protocol.read(wire.bytes.toByteArray().inputStream()) as Frame.Control
                assertEquals(Type.BATTERY_STATE,sent.type);assertEquals(json(),sent.body)
            }
        }
    }
    @Test fun revokedSessionWaitingForWriterEmitsNothing()=runBlocking(Dispatchers.IO) {
        fixture {_,connection,binding,wire->
            coroutineScope {
                val queued=CompletableDeferred<Deferred<Boolean>>()
                connection.withWriteLockForTest {
                    queued.complete(async(start=CoroutineStart.UNDISPATCHED) {
                        connection.sendPhone(Frame.Control(Type.RING_STATE,json("ringing" to false)),binding)
                    })
                    connection.bindingChanged()
                }
                assertFalse(queued.await().await());assertEquals(0,wire.bytes.size())
            }
        }
    }
    /** The first-byte check rebuilds the frame from current settings. [expected]
     * is the body that must reach the wire, or null when nothing may be sent. */
    private suspend fun beforeFirstByte(change:suspend (AppGraph,ConnectionManager)->Unit,expected:(Type)->com.google.gson.JsonObject?) {
        for(type in listOf(Type.BATTERY_STATE,Type.RING_STATE))fixture {app,connection,binding,wire->
            coroutineScope {
                wire.stallBeforeBytes=true
                val frame=if(type==Type.BATTERY_STATE)Frame.Control(type,json("level" to 42,"charging" to false))
                    else Frame.Control(type,json("ringing" to false))
                val sending=async(Dispatchers.IO) {connection.sendPhone(frame,binding)}
                try {
                    assertTrue(wire.entered.await(5,TimeUnit.SECONDS))
                    withTimeout(2000) {change(app,connection)}
                }finally {wire.release.countDown()}
                val body=expected(type)
                if(body==null) {assertFalse(sending.await());assertEquals(0,wire.bytes.size())}
                else {
                    assertTrue(sending.await())
                    val input=wire.bytes.toByteArray().inputStream()
                    val sent=Protocol.read(input) as Frame.Control
                    assertEquals(type,sent.type);assertEquals(body,sent.body);assertEquals(0,input.available())
                }
            }
        }
    }
    @Test fun pauseBeforeFirstByteSendsClearedPhoneState()=runBlocking(Dispatchers.IO) {
        beforeFirstByte({app,_->app.preferences.toggle("paused",true)}) {type->
            if(type==Type.BATTERY_STATE)json() else json("ringing" to false)
        }
    }
    @Test fun permissionRoundTripBeforeFirstByteRebuildsPhoneState()=runBlocking(Dispatchers.IO) {
        beforeFirstByte({app,_->
            app.preferences.toggle("showBatteryLevel",false);app.preferences.toggle("allowRinging",false)
            app.preferences.toggle("showBatteryLevel",true);app.preferences.toggle("allowRinging",true)
        }) {type->if(type==Type.BATTERY_STATE)json("level" to 42,"charging" to false) else json("ringing" to false)}
    }
    @Test fun batteryHiddenBeforeFirstByteSendsClear()=runBlocking(Dispatchers.IO) {
        beforeFirstByte({app,_->app.preferences.toggle("showBatteryLevel",false)}) {type->
            if(type==Type.BATTERY_STATE)json() else json("ringing" to false)
        }
    }
    @Test fun replacedSessionBeforeFirstByteRejectsPhoneState()=runBlocking(Dispatchers.IO) {
        beforeFirstByte({_,connection->connection.bindingChanged()}) {null}
    }
    @Test fun smsOnlySessionSendsNoBatteryButKeepsRing()=runBlocking(Dispatchers.IO) {
        fixture {_,connection,binding,wire->
            connection.field("smsOnlyRoute",true)
            assertFalse(connection.sendPhone(Frame.Control(Type.BATTERY_STATE,json("level" to 42,"charging" to false)),binding))
            assertEquals(0,wire.bytes.size())
            assertTrue(connection.sendPhone(Frame.Control(Type.RING_STATE,json("ringing" to false)),binding))
            assertEquals(Type.RING_STATE,(Protocol.read(wire.bytes.toByteArray().inputStream()) as Frame.Control).type)
        }
    }
    @Test fun desktopOfferNeedsNegotiationAndDisappearsBeforeAStalledWrite()=runBlocking(Dispatchers.IO) {
        fixture {app,connection,binding,wire->
            val desk=app.agentAlerts.desktops
            val now=System.currentTimeMillis()
            val row=AgentAlert().apply {
                id=randomId();peerId="source";expiry=now+60_000
                payload=json("id" to id,"op" to "show","project" to "Example","line1" to "Action",
                    "created" to now,"expiry" to expiry,"desktop" to json(
                        "environment" to "env-1","targets" to listOf(binding.pin))).toString()
            }
            val machine=io.github.stantonmatt.pneu.features.AgentAlertMachine()
            desk.update(listOf(row),machine,now,0,quiet=false)
            coroutineScope {
                val first=CompletableDeferred<Frame.Control>()
                val sender=launch {desk.publish(binding){first.complete(it)}}
                val frame=withTimeout(2000){first.await()}
                sender.cancelAndJoin()
                assertFalse(connection.sendPhone(frame,binding))
                connection.field("ownCapabilities",SmsReceiveCapabilities.forRoute(false,false).toSet())
                connection.field("capabilities",setOf("mesh",CAP_ALERT,CAP_DESKTOP_ALERT))
                assertTrue(connection.sendPhone(frame,binding))
                assertEquals(frame,Protocol.read(wire.bytes.toByteArray().inputStream()))
                wire.bytes.reset()
                val queued=CompletableDeferred<Deferred<Boolean>>()
                connection.withWriteLockForTest {
                    val pending=async(start=CoroutineStart.UNDISPATCHED){connection.sendPhone(frame,binding)}
                    desk.update(emptyList(),machine,now+1,1,quiet=false)
                    queued.complete(pending)
                }
                assertFalse(queued.await().await())
                assertEquals(0,wire.bytes.size())
            }
        }
    }
    @Test fun cancelWaitsForResumeNegotiatedByBothSides()=runBlocking(Dispatchers.IO) {
        fixture {app,connection,binding,wire->
            app.queue.insertPendingCancel(PendingCancel().apply {
                peerId=binding.pcId;transferId="partial";pin=binding.pin;generation=binding.generation
            })
            fun flush()=ConnectionManager::class.java.getDeclaredField("cancelFlush").apply {isAccessible=true}.get(connection)
            // The computer offers resume, but this SMS-only HELLO did not.
            connection.field("capabilities",setOf("mesh",CAP_FILE_RESUME))
            connection.field("ownCapabilities",SmsReceiveCapabilities.forRoute(true,false).toSet())
            connection.cancelTransfer("media")
            assertNull(flush());assertEquals(0,wire.bytes.size())
            assertEquals("partial",app.queue.pendingCancels(binding.pcId).single().transferId)
            connection.field("ownCapabilities",SmsReceiveCapabilities.forRoute(false,false).toSet())
            connection.cancelTransfer("media")
            assertNotNull(flush())
        }
    }
    /** Every round is one session of the real sender, cut after READY(offset), before READY
     * (null) or by cancellation from its reader, and yields the wait before the next try. */
    @Test fun interruptedDeliveryStaysQueuedAndWaitsLongerOnlyWithoutReceiverProgress()=runBlocking(Dispatchers.IO) {
        fixture {app,connection,binding,_->
            assertFalse("Factory setting: Queue for offline devices",app.preferences.read().queue)
            val id="d".repeat(32);val file=File(app.context.cacheDir,"interrupted.bin").apply {writeBytes(ByteArray(2*CHUNK_SIZE))}
            fun row(media:String,transfer:String)=Outgoing().apply {
                mediaId=media;transferId=transfer;peerId=binding.pcId;bindingGeneration=binding.generation;kind="file";automatic=false
                path=file.path;fileName="a.bin";mime="application/octet-stream";size=file.length();hash=sha256(file.readBytes());createdAt=1
            }
            app.queue.insert(row("cut",id).apply {orderId=1});app.queue.insert(row("sibling","e".repeat(32)).apply {orderId=2})
            connection.field("settingsReady",true);connection.field("activePin",binding.pin)
            connection.field("capabilities",setOf("files",CAP_FILE_RESUME));connection.field("ownCapabilities",setOf(CAP_FILE_RESUME))
            suspend fun cut(offset:Long?,cancel:Boolean=false):Long=coroutineScope {
                val began=CompletableDeferred<Unit>()
                connection.afterFileFrameFlushed={
                    if(cancel)began.complete(Unit)
                    else if(offset==null || !began.complete(Unit))throw java.io.IOException("Connection cut")
                    else (ConnectionManager::class.java.getDeclaredField("filePhase").apply {isAccessible=true}.get(connection) as FileSendPhase)
                        .response(Frame.Control(Type.FILE_READY,json("transfer_id" to id,"offset" to offset)))
                }
                val sending=launch {
                    try {connection.transfer(app.queue.delivery("cut",binding.pcId),binding,RetryDeadlines({1000},{0}));fail("Not interrupted")}
                    catch(_:TransportFailure) {}
                }
                if(cancel) {withTimeout(5000) {began.await()};sending.cancel()}
                sending.join()
                val saved=app.queue.delivery("cut",binding.pcId)
                assertEquals("waiting",saved.state);assertEquals("connection_lost",saved.error)
                val next=QueueSchedule.choose(app.queue.pendingPeer(binding.pcId),1000,{it.nextAttempt}).row!!.mediaId
                assertEquals("A waiting delivery never blocks its siblings",if(saved.nextAttempt==0L)"cut" else "sibling",next)
                if(saved.nextAttempt==0L)0 else saved.nextAttempt-1000
            }
            assertEquals(listOf(0L,2000L,4000L),listOf(cut(0),cut(null),cut(0,cancel=true)))
            val chunk=CHUNK_SIZE.toLong()
            assertEquals("Receiver progress starts over",listOf(0L,2000L),listOf(cut(chunk),cut(chunk)))
            assertEquals(listOf(4000L,8000L,16000L,32000L,60000L,60000L),List(6) {cut(if(it%2==0)0 else null)})
        }
    }
    @Test fun savedAddressesComeBeforeDiscoveredOnesAndAreNeverPushedOut()=runBlocking(Dispatchers.IO) {
        fixture {app,connection,binding,_->
            fun lan(net:Int,count:Int)=List(count) {Endpoint("192.168.$net.${it+1}",47821)}
            val last=Endpoint("10.0.0.9",47821);val saved=lan(1,12);val tailscale=List(4) {Endpoint("100.64.0.${it+1}",47821)};val found=lan(2,40)
            @Suppress("UNCHECKED_CAST") val discovery=ConnectionManager::class.java.getDeclaredField("discovery").apply {isAccessible=true}.get(connection) as MutableMap<String,Pair<String,List<Endpoint>>>
            discovery["other"]="f".repeat(64) to lan(3,1);discovery["pc"]=binding.pin to found+saved.first()+Endpoint("100.64.9.9",47821)
            val p=app.preferences.read().let {it.copy(peer=it.devices.single().copy(addresses=tailscale+saved),lastLan=last.toString())}
            assertEquals(listOf(last)+saved+tailscale+found.take(7),connection.candidates(p))
            assertEquals(listOf(last)+saved+found.take(11),connection.candidates(p.copy(tailscale=false)))
            assertEquals(tailscale,connection.candidates(p.copy(wifi=false)))
            // Pairing: the scanned addresses lead, also before the last good one of an older pairing.
            val scanned=Invitation(1,"PC",binding.pin,tailscale.take(1)+saved.take(1),"0".repeat(64),0)
            app.connection.setAttempt(PairingAttempt("scan",scanned,p,emptyMap()))
            assertEquals(saved.take(1)+tailscale.take(1)+found.take(22),connection.candidates(p))
        }
    }
}
