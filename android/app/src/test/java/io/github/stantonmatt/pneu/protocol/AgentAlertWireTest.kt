package io.github.stantonmatt.pneu.protocol

import org.junit.Assert.*
import org.junit.Test

class AgentAlertWireTest {
    private fun alert()=json("id" to "01".repeat(16),"op" to "show","project" to "Demo","line1" to "A".repeat(120),"created" to 1000,"expiry" to 43_201_000)
    @Test fun unicodeLimitsAndDatesMatchRust() {
        val a=alert();AgentAlertWire.validate(Type.ALERT,a)
        for(s in listOf("A".repeat(121),"x\ny","")){a.addProperty("line1",s);assertTrue(runCatching {AgentAlertWire.validate(Type.ALERT,a)}.isFailure)}
        a.addProperty("line1","😀".repeat(120));AgentAlertWire.validate(Type.ALERT,a)
        a.addProperty("due","2026-02-29");assertTrue(runCatching {AgentAlertWire.validate(Type.ALERT,a)}.isFailure)
        a.addProperty("due","2028-02-29");AgentAlertWire.validate(Type.ALERT,a)
        a.addProperty("expiry",43_201_001);assertTrue(runCatching {AgentAlertWire.validate(Type.ALERT,a)}.isFailure)
    }
    @Test fun outcomesRequireExactlyTheirOwnFields() {
        val s=json("id" to "01".repeat(16),"state" to "snoozed","created" to 1000)
        assertTrue(runCatching {AgentAlertWire.validate(Type.ALERT_STATE,s)}.isFailure)
        s.addProperty("until",123);AgentAlertWire.validate(Type.ALERT_STATE,s)
        s.addProperty("state","done");assertTrue(runCatching {AgentAlertWire.validate(Type.ALERT_STATE,s)}.isFailure)
        s.remove("until");AgentAlertWire.validate(Type.ALERT_STATE,s)
        s.addProperty("seq",3);AgentAlertWire.validate(Type.ALERT_STATE,s)
        s.addProperty("seq",-1);assertTrue(runCatching {AgentAlertWire.validate(Type.ALERT_STATE,s)}.isFailure)
        s.addProperty("seq",MAX_TIMESTAMP+1);assertTrue(runCatching {AgentAlertWire.validate(Type.ALERT_STATE,s)}.isFailure)
    }
}
