package io.github.stantonmatt.pneu.features

import io.github.stantonmatt.pneu.data.AgentAlert
import io.github.stantonmatt.pneu.data.DeliveryBinding
import io.github.stantonmatt.pneu.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class DesktopAlertsTest {
    private val phone=DesktopAlerts()
    private val machine=AgentAlertMachine()
    private val a=DeliveryBinding("phone","a".repeat(64),"a",1,"first")
    private val b=DeliveryBinding("phone","b".repeat(64),"b",1,"second")
    private val row=AgentAlert().apply {
        id="12".repeat(16);peerId="a";receivedAt=1000;expiry=43_201_000
        payload=json("id" to id,"op" to "show","project" to "Demo","line1" to "Action",
            "created" to receivedAt,"expiry" to expiry,"desktop" to json(
                "environment" to "env-1","targets" to listOf(a.pin,b.pin))).toString()
    }
    private fun tick(time:Long,sleep:Boolean=false,call:Boolean=false):AgentAlert? {
        val rows=listOf(row)
        return machine.reconcile(rows,time,sleep,call,desktop=phone.update(rows,machine,time,time,quiet=sleep || call))
    }

    @Test fun firstDisplayGetsOneChimeEvenWhenTwoComputersAreActive()=runTest {
        val frames=Channel<Frame.Control>(Channel.UNLIMITED)
        backgroundScope.launch {phone.publish(b){frames.send(it)}}
        tick(1000)
        val offer=frames.receive()
        val id=offer.body["id"].asString
        fun chime(pc:DeliveryBinding)=phone.current(pc,id)!!.body.getAsJsonObject("desktop").has("chime")
        assertFalse(chime(b))
        phone.report(b,id,true,1100)
        phone.report(a,id,true,1150)
        assertNull(tick(1200))
        val grant=frames.receive()
        val bytes=java.io.ByteArrayOutputStream()
        Protocol.write(bytes,grant)
        val decoded=Protocol.read(bytes.toByteArray().inputStream()) as Frame.Control
        assertTrue(decoded.body.getAsJsonObject("desktop")["chime"].asBoolean)
        assertFalse(offer.body.getAsJsonObject("desktop").has("chime"))
        assertFalse(chime(a))
        phone.report(b,id,true,6100)
        assertFalse(chime(b))
        phone.disconnect(b)
        tick(6200)
        assertFalse(chime(a))
        phone.report(b,id,true,6300)
        tick(6400)
        assertFalse(chime(b))
    }

    @Test fun mutedDesktopNoticesDoNotChimeLater()=runTest {
        val frames=Channel<Frame.Control>(Channel.CONFLATED)
        backgroundScope.launch {phone.publish(a){frames.send(it)}}
        for(sleep in listOf(true,false)) {
            row.payload=row.payload.replace("Action","Action!")
            tick(1000,sleep,!sleep)
            var frame=frames.receive()
            if(frame.body["op"].asString=="withdraw")frame=frames.receive()
            val id=frame.body["id"].asString
            phone.report(a,id,true,1100)
            tick(1200,sleep,!sleep)
            assertFalse(phone.current(a,id)!!.body.getAsJsonObject("desktop").has("chime"))
            tick(1300)
            assertFalse(phone.current(a,id)!!.body.getAsJsonObject("desktop").has("chime"))
        }
    }

    @Test fun onlyLiveAuthorizedSessionsHoldSoundAndOnlyForTheCurrentOffer()=runTest {
        val frames=Channel<Frame.Control>(Channel.UNLIMITED)
        backgroundScope.launch {phone.publish(b){frames.send(it)}}
        assertNull(tick(1000))
        val show=frames.receive()
        Protocol.validate(show.type,show.body)
        val id=show.body["id"].asString
        assertNotEquals(row.id,id)
        assertEquals(0,show.body["desktop"].asJsonObject["targets"].asJsonArray.size())
        val other=b.copy(pin="f".repeat(64))
        assertNull(phone.current(other,id))
        phone.report(other,id,true,2000)
        assertSame(row,tick(4000))
        phone.report(b,id,true,4100)
        assertNull(tick(4200))
        assertEquals("queued",agentAlertReportedState(row.state))
        phone.report(a,id,true,4300)
        phone.disconnect(b)
        assertNull(tick(4400))
        phone.report(a,id,false,4500)
        assertSame(row,tick(4600))
        assertEquals("ringing",row.state)
        machine.choose(row,"snoozed",4700,5)
        assertNull(tick(5000))
        val withdrawal=frames.receive()
        Protocol.validate(withdrawal.type,withdrawal.body)
        assertEquals("withdraw",withdrawal.body["op"].asString)
        assertNull(tick(304700))
        assertNotEquals(id,frames.receive().body["id"].asString)
        phone.report(b,id,true,305000)
        assertSame(row,tick(307700))
    }

    @Test fun renewedPresenceHasNoClickDeadlineAndFailurePreservesCallAndSleep()=runTest {
        assertNull(tick(1000))
        val frames=Channel<Frame.Control>(Channel.CONFLATED)
        backgroundScope.launch {phone.publish(a){frames.send(it)}}
        val id=frames.receive().body["id"].asString
        for(t in 2000L..602000L step 5000L) {
            phone.report(a,id,true,t)
            assertNull(tick(t))
        }
        assertNull(tick(617000,call=true));assertEquals("waiting_call",row.state)
        assertNull(tick(618000,sleep=true));assertEquals("waiting_sleep",row.state)
        assertSame(row,tick(619000))
        machine.choose(row,"done",620000)
        assertNull(tick(621000))
        assertNull(phone.current(a,id))
    }

    @Test fun desktopRenewsWhilePhoneSleepsBetweenScheduledDeadlines()=runTest {
        val frames=Channel<Frame.Control>(Channel.CONFLATED)
        backgroundScope.launch {phone.publish(a){frames.send(it)}}
        assertNull(tick(1000))
        val id=frames.receive().body["id"].asString
        assertTrue(phone.report(a,id,true,1200))
        assertNull(tick(4000))
        // No one-second phone ticks or phone-initiated refresh between wakeups.
        for(t in listOf(6200L,11200L))assertFalse(phone.report(a,id,true,t))
        assertNull(tick(16200))
        assertEquals("waiting_pc",row.state)
        assertTrue(phone.report(a,id,false,16300))
        assertSame(row,tick(16300))
        assertTrue(phone.report(a,id,true,16400))
        assertNull(tick(16400))
        assertTrue(phone.disconnect(a))
        assertSame(row,tick(16500))
        assertFalse(phone.disconnect(a))
    }

    @Test fun oldAlertsStillRingAndPcWaitCannotSurviveProcessDeathOrExpiry() {
        val original=row.payload
        row.payload="{}"
        assertSame(row,tick(1000))
        row.payload=original
        assertNull(tick(1500))
        assertEquals("waiting_pc",row.state)
        val restarted=AgentAlertMachine()
        assertSame(row,restarted.reconcile(listOf(row),2000,false,false))
        assertNull(tick(row.expiry))
        assertEquals("expired",row.state)
    }
}
