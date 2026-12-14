package io.github.stantonmatt.pneu.features

import com.google.gson.JsonParser
import io.github.stantonmatt.pneu.data.AgentAlert
import io.github.stantonmatt.pneu.data.DeliveryBinding
import io.github.stantonmatt.pneu.protocol.*
import kotlinx.coroutines.flow.MutableStateFlow

/** Phone-owned, in-memory offers. A desktop can postpone sound, never resolve an alert. */
internal class DesktopAlerts {
    private class Offer(val payload:String, val start:Long) {
        val id=randomId()
        val body=JsonParser.parseString(payload).asJsonObject
        val targets=body.getAsJsonObject("desktop").getAsJsonArray("targets").map {it.asString}
        val sessions=mutableMapOf<DeliveryBinding,Long>()
        var chimeDecided=false
        var chimeFor:DeliveryBinding?=null
        val until get()=maxOf(start+3_000, sessions.values.maxOrNull() ?: 0L)
        init {
            body.addProperty("id",id)
            body.remove("suggest")
            body.getAsJsonObject("desktop").remove("chime")
            body.getAsJsonObject("desktop").add("targets",com.google.gson.JsonArray())
        }
    }
    private var offers=emptyMap<String,Offer>()
    private val changes=MutableStateFlow(0L)
    private var refreshAt=0L

    // Elapsed time bounds stale claims across suspend and wall-clock adjustments.
    @Synchronized fun update(rows:List<AgentAlert>,machine:AgentAlertMachine,now:Long,elapsed:Long,quiet:Boolean):Map<String,Long> {
        val next=buildMap {
            for(row in rows) {
                if(!machine.live(row) || row.expiry<=now || row.state=="snoozed" && row.nextAt>now)continue
                val key=machine.key(row)
                val existing=offers[key]?.takeIf {it.payload==row.payload}
                if(existing!=null)put(key,existing)
                else if(JsonParser.parseString(row.payload).asJsonObject.has("desktop")) {
                    val offer=Offer(row.payload,elapsed)
                    if(offer.targets.isNotEmpty())put(key,offer)
                }
            }
        }
        var grant=false
        for(offer in next.values) {
            offer.sessions.values.removeAll {it<=elapsed}
            // First display wins across PCs. Never catch up on a muted chime.
            if(quiet || offer.chimeFor !in offer.sessions)offer.chimeFor=null
            if(!offer.chimeDecided && offer.sessions.isNotEmpty()) {
                offer.chimeDecided=true
                if(!quiet) {
                    offer.chimeFor=offer.sessions.keys.first()
                    grant=true
                }
            }
        }
        if(grant || next!=offers || next.isNotEmpty() && elapsed>=refreshAt) {
            offers=next
            refreshAt=elapsed+5_000
            changes.value++
        }
        return offers.mapNotNull { (key,offer)->
            (offer.until-elapsed).takeIf {it>0}?.let {key to (now+it)}
        }.toMap()
    }

    // A change of owner needs an immediate reconcile, even if the phone's timer is asleep.
    @Synchronized fun report(binding:DeliveryBinding,id:String,shown:Boolean,elapsed:Long):Boolean {
        val offer=offers.values.find {it.id==id && binding.pin in it.targets} ?: return false
        if(offer.chimeFor==binding)offer.chimeFor=null // renewal or release
        return if(shown)offer.sessions.put(binding,elapsed+15_000)==null
            else offer.sessions.remove(binding)!=null
    }
    @Synchronized fun disconnect(binding:DeliveryBinding):Boolean {
        var released=false
        for(offer in offers.values)if(offer.sessions.remove(binding)!=null) {
            if(offer.chimeFor==binding)offer.chimeFor=null
            released=true
        }
        return released
    }
    @Synchronized fun current(binding:DeliveryBinding,id:String):Frame.Control? =
        offers.values.find {it.id==id && binding.pin in it.targets}?.let {offer->
            val body=if(offer.chimeFor==binding)offer.body.deepCopy().apply {
                getAsJsonObject("desktop").addProperty("chime",true)
            } else offer.body
            Frame.Control(Type.ALERT,body)
        }

    /** One writer per authenticated session. A replacement gets a fresh id, also after snooze. */
    suspend fun publish(binding:DeliveryBinding,send:suspend (Frame.Control)->Unit) {
        var previous=emptySet<String>()
        changes.collect {
            val ids=synchronized(this) { offers.values.filter {binding.pin in it.targets}.map {it.id}.toSet() }
            for(id in previous-ids)send(Frame.Control(Type.ALERT,json("id" to id,"op" to "withdraw",
                "project" to "Pneu","line1" to "Withdrawn","created" to 1L,"expiry" to 2L)))
            for(id in ids)current(binding,id)?.let {send(it)}
            previous=ids
        }
    }
}
