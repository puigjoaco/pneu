package io.github.stantonmatt.pneu.protocol

import com.google.gson.JsonObject
import java.time.LocalDate

object AgentAlertWire {
    val fields=setOf("id","op","project","emoji","thread","thread_ref","line1","line2","suggest","due","created","expiry","desktop")
    private fun text(o:JsonObject,key:String,max:Int):String=ExtensionWire.string(o[key],max*4).also {
        require(it.isNotBlank() && it.codePointCount(0,it.length)<=max && it.none(Char::isISOControl)) {"Invalid alert $key"}
    }
    fun day(value:String):Boolean=runCatching {value.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")) && LocalDate.parse(value).year>0}.getOrDefault(false)
    fun validate(type:Type,o:JsonObject) {
        require(ExtensionWire.string(o["id"],32).matches(Regex("[0-9a-f]{32}")))
        if(type==Type.ALERT) {
            require(ExtensionWire.string(o["op"],8) in setOf("show","withdraw"))
            text(o,"project",128);text(o,"line1",120)
            for((key,max) in listOf("emoji" to 16,"thread" to 128,"thread_ref" to 2048,"line2" to 120,"suggest" to 500))if(o.has(key))text(o,key,max)
            if(o.has("due"))require(day(ExtensionWire.string(o["due"],10)))
            if(o.has("desktop")) {
                val desktop=o.getAsJsonObject("desktop")
                require(ExtensionWire.string(desktop["environment"],128).matches(Regex("[A-Za-z0-9_-]+")))
                val targets=desktop.getAsJsonArray("targets")
                require(targets.size()<=16 && targets.all { ExtensionWire.string(it,64).matches(Regex("[0-9a-f]{64}")) })
                if(desktop.has("chime"))require(targets.size()==0 && desktop["chime"].asJsonPrimitive.isBoolean)
            }
            val created=ExtensionWire.number(o["created"],MAX_TIMESTAMP);val expiry=ExtensionWire.number(o["expiry"],MAX_TIMESTAMP)
            require(expiry>created && expiry-created<=43_200_000)
        }else {
            ExtensionWire.number(o["created"],MAX_TIMESTAMP)
            if(o.has("seq"))ExtensionWire.number(o["seq"],MAX_TIMESTAMP)
            val state=ExtensionWire.string(o["state"],16)
            require(state in setOf("ringing","snoozed","calendar","done","withdrawn","expired","waiting_sleep","waiting_call","queued"))
            require((state=="snoozed")==o.has("until") && (state=="calendar")==o.has("day"))
            if(o.has("until"))ExtensionWire.number(o["until"],MAX_TIMESTAMP)
            if(o.has("day"))require(day(ExtensionWire.string(o["day"],10)))
        }
    }
}
