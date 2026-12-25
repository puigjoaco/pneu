package io.github.stantonmatt.pneu.features

import io.github.stantonmatt.pneu.data.AgentAlert
import org.junit.Assert.*
import org.junit.Test
import java.time.*

class AgentAlertMachineTest {
    private fun alert(id:String="a",at:Long=1000)=AgentAlert().apply {this.id=id;peerId="pc";receivedAt=at;expiry=at+43_200_000}
    @Test fun alertHeaderIdentifiesTheThreadWithoutRepeatingTheProject() {
        val row=alert()
        row.payload="""{"project":"Office","emoji":"⚖️","thread":"  Case review  ","thread_ref":"private/id"}"""
        assertEquals("⚖️ Case review",alertHeader(row))
        row.payload="""{"project":"Office","thread":"Deadline"}"""
        assertEquals("🔔 Deadline",alertHeader(row))
        row.payload="""{"project":"Office","emoji":"⚖️"}"""
        assertEquals("⚖️ Office",alertHeader(row))
        row.payload="""{"project":"Office"}"""
        assertEquals("🔔 Office",alertHeader(row))
    }
    @Test fun ringAndSilenceRepeatWithoutLimit() {
        val m=AgentAlertMachine();val a=alert();val rows=listOf(a)
        assertSame(a,m.reconcile(rows,1000,false,false));assertEquals("ringing",a.state);assertEquals(61000,a.nextAt)
        m.silence(a,2000,true);assertEquals("silenced",a.state);assertEquals(302000,a.nextAt)
        m.reconcile(rows,302000,false,false);assertEquals("ringing",a.state)
        for(i in 1..20){val end=a.nextAt;m.reconcile(rows,end,false,false);assertEquals("between_rings",a.state);assertEquals(end+300000,a.nextAt);m.reconcile(rows,a.nextAt,false,false);assertEquals("ringing",a.state)}
    }
    @Test fun queueHandoffIsSilentAndSnoozeReleasesSlot() {
        val m=AgentAlertMachine();val a=alert();val b=alert("b",2000);val rows=listOf(a,b)
        m.reconcile(rows,3000,false,false);assertEquals("ringing",a.state);assertEquals("queued",b.state);assertEquals(2,m.total)
        m.choose(a,"snoozed",4000,15);assertSame(b,m.reconcile(rows,4000,false,false));assertEquals("silenced",b.state);assertEquals(304000,b.nextAt)
        m.choose(b,"done",5000);assertNull(m.reconcile(rows,5000,false,false));assertEquals("snoozed",a.state)
        assertSame(a,m.reconcile(rows,904000,false,false));assertEquals("ringing",a.state)
    }
    @Test fun callWaitLastsHoweverLongTheCallLastsAndSleepWins() {
        val m=AgentAlertMachine();val a=alert();val rows=listOf(a)
        m.reconcile(rows,1000,false,false);m.reconcile(rows,2000,false,true);assertEquals("waiting_call",a.state)
        m.reconcile(rows,3_600_000,false,true);assertEquals("waiting_call",a.state)
        m.reconcile(rows,3_600_001,true,true);assertEquals("waiting_sleep",a.state);assertTrue(a.waitedSleep)
        m.reconcile(rows,3_600_002,false,true);assertEquals("waiting_call",a.state)
        m.reconcile(rows,3_600_003,false,false);assertEquals("ringing",a.state)
    }
    @Test fun closingAnAlertDuringACallOrTheNightDoesNotSilenceTheNextOne() {
        for(sleep in listOf(false,true)) {
            val m=AgentAlertMachine();val a=alert();val b=alert("b",60_000);val rows=mutableListOf(a)
            m.reconcile(rows,1000,false,false);assertEquals("ringing",a.state)
            m.reconcile(rows,2000,sleep,!sleep);m.choose(a,"done",3000);m.reconcile(rows,3000,sleep,!sleep)
            rows+=b;m.reconcile(rows,60_000,sleep,!sleep)
            assertSame(b,m.reconcile(rows,120_000,false,false));assertEquals("ringing",b.state)
        }
    }
    @Test fun withdrawalAndExpiryNeverRingAgain() {
        val m=AgentAlertMachine();val a=alert();val b=alert("b",2000);val rows=listOf(a,b)
        m.reconcile(rows,3000,false,false);m.choose(a,"withdrawn",4000);m.reconcile(rows,4000,false,false);assertEquals("ringing",b.state)
        m.reconcile(rows,b.expiry,false,false);assertEquals("expired",b.state);assertNull(m.active)
    }
    @Test fun calendarClosesPendingWithoutLosingHistory() {
        val m=AgentAlertMachine();val a=alert();m.reconcile(listOf(a),1000,false,false);m.choose(a,"calendar",2000)
        assertNull(m.reconcile(listOf(a),a.expiry+1,false,false));assertEquals("calendar",a.state)
    }
    @Test fun aDueSnoozeJoinsTheVisibleQueueWithoutInterruptingTheCurrentAlert() {
        val m=AgentAlertMachine();val a=alert();val b=alert("b",2000)
        b.state="snoozed";b.nextAt=10000
        m.reconcile(listOf(a,b),3000,false,false);assertEquals(1,m.total)
        assertSame(a,m.reconcile(listOf(a,b),10000,false,false));assertEquals("queued",b.state);assertEquals(2,m.total)
    }
    @Test fun onlyExplicitSnoozeEndsAnAgentWait() {
        assertEquals("queued",agentAlertReportedState("silenced"));assertEquals("queued",agentAlertReportedState("between_rings"))
        assertEquals("snoozed",agentAlertReportedState("snoozed"));assertEquals("done",agentAlertReportedState("done"))
    }
    @Test fun coveredProximityDoesNotSilenceAndCallNeedsThreeNormalSeconds() {
        val a=alert();val m=AgentAlertMachine();m.reconcile(listOf(a),1000,false,false)
        m.silence(a,2000,true,covered=true);assertEquals("ringing",a.state)
        m.silence(a,3000,false);assertEquals("between_rings",a.state)
        val call=AgentCallGate();assertFalse(call.waiting(false,0));assertTrue(call.waiting(true,100));assertTrue(call.waiting(true,3_600_000))
        assertTrue(call.waiting(false,3_600_001));assertTrue(call.waiting(false,3_603_000));assertFalse(call.waiting(false,3_603_001))
    }
    @Test fun explicitSnoozeSurvivesCallsAndSleepEvenAcrossRestart() {
        val a=alert();val m=AgentAlertMachine();m.reconcile(listOf(a),1000,false,false)
        m.choose(a,"snoozed",2000,60);val until=a.nextAt
        m.reconcile(listOf(a),3000,false,true);assertEquals("snoozed",a.state)
        AgentAlertMachine().reconcile(listOf(a),4000,true,true);assertEquals(until,a.nextAt)
        val fresh=AgentAlertMachine();assertNull(fresh.reconcile(listOf(a),5000,false,false))
        assertEquals("snoozed",a.state);assertEquals(until,a.nextAt)
        fresh.reconcile(listOf(a),until,true,false);assertEquals("waiting_sleep",a.state)
        fresh.reconcile(listOf(a),until+1,false,false);assertEquals("ringing",a.state)
    }
    @Test fun freshMachineRecoversCycleOwnerBeforeQueuedAlertAndHonoursDeadlines() {
        val a=alert();val b=alert("b",2000);val rows=listOf(a,b)
        val m=AgentAlertMachine();m.reconcile(rows,3000,false,false);m.silence(a,4000,false)
        val fresh=AgentAlertMachine();assertSame(a,fresh.reconcile(rows,5000,false,false))
        assertEquals("between_rings",a.state);assertEquals(304000,a.nextAt);assertEquals("queued",b.state)
        a.state="ringing";a.nextAt=61000
        assertSame(a,AgentAlertMachine().reconcile(rows,10000,false,false));assertEquals(61000,a.nextAt)
        AgentAlertMachine().reconcile(rows,62000,false,false)
        assertEquals("between_rings",a.state);assertEquals(361000,a.nextAt)
    }
    @Test fun resumingSameAlertDoesNotAdvanceQueuePosition() {
        val a=alert();val m=AgentAlertMachine();m.reconcile(listOf(a),1000,false,false)
        repeat(3){m.reconcile(listOf(a),2000,false,true);m.reconcile(listOf(a),3000,false,false);assertEquals(1,m.position);assertEquals(1,m.total)}
    }
    @Test fun coldNotificationOpensIdentifiedRowSilentlyBeforeReconciliation() {
        val a=alert().apply {state="ringing";nextAt=61000};val m=AgentAlertMachine()
        openAlertSilently(m,a,2000);assertSame(a,m.reconcile(listOf(a),2000,false,false,true))
        assertEquals("silenced",a.state);assertEquals(302000,a.nextAt)
    }
    @Test fun localTestHasNoRepeatAndAnyChoiceOrExitEndsIt() {
        val session=AgentAlertTestSession();val a=alert();session.start(a,1000)
        session.tick(61000);assertEquals("silenced",a.state)
        session.tick(1_000_000);assertEquals("silenced",a.state)
        session.finish();assertEquals("done",a.state);session.clear();assertNull(session.row)
    }
    @Test fun notificationUpdatesWhenOnlyDisplayedContentChanges() {
        val a=alert().apply {payload="old"};val before=agentAlertNotificationSignature(a)
        a.payload="updated";assertNotEquals(before,agentAlertNotificationSignature(a))
    }
    @Test fun returningSnoozeJoinsAtItsDeadlineBehindAlreadyQueuedAlertsAfterRecovery() {
        val a=alert();val b=alert("b",2000);val c=alert("c",3000)
        val rows=listOf(a,b,c);val m=AgentAlertMachine()
        m.reconcile(rows,1000,false,false);m.choose(a,"snoozed",2000,5)
        assertSame(b,m.reconcile(rows,3000,false,false))
        val deadline=a.nextAt
        m.reconcile(rows,deadline,false,false)
        assertEquals("queued",a.state);assertEquals(deadline,a.queuedAt)
        // Room persists queuedAt even after snoozed has become queued.
        val recovered=AgentAlertMachine();assertSame(b,recovered.reconcile(rows,deadline+1,false,false))
        recovered.choose(b,"done",deadline+2)
        assertSame(c,recovered.reconcile(rows,deadline+2,false,false))
        recovered.choose(c,"done",deadline+3)
        assertSame(a,recovered.reconcile(rows,deadline+3,false,false))
    }
    @Test fun calendarCutoffUsesLocalTimeAndDueTodayException() {
        val today=LocalDate.of(2026,12,10)
        assertEquals(today,alertCalendarDay(today,LocalTime.of(20,59),null))
        assertEquals(today.plusDays(1),alertCalendarDay(today,LocalTime.of(21,0),null))
        assertEquals(today,alertCalendarDay(today,LocalTime.of(23,59),today.toString()))
        assertEquals(today.plusDays(1),alertCalendarDay(today,LocalTime.of(23,59),today.plusDays(2).toString()))
    }
    @Test fun sleepWindowHandlesMidnightAndDisabledEqualBounds() {
        assertTrue(inSleepWindow(LocalTime.of(23,0),1380,480));assertTrue(inSleepWindow(LocalTime.of(7,59),1380,480));assertFalse(inSleepWindow(LocalTime.of(8,0),1380,480));assertFalse(inSleepWindow(LocalTime.NOON,0,0))
        assertTrue(inSleepWindow(LocalTime.of(14,0),780,900));assertFalse(inSleepWindow(LocalTime.of(15,0),780,900))
    }
}
