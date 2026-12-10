package io.github.stantonmatt.pneu.features

import android.content.*
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars as C
import io.github.stantonmatt.pneu.data.AgentAlert
import com.google.gson.JsonParser
import java.time.*

internal data class AlertCalendarChoice(val id:Long,val name:String,val account:String)
/** All-day events are always midnight UTC, never an alarm or a timed event. */
internal class AgentAlertCalendar(private val context:Context) {
    fun choices():List<AlertCalendarChoice> {
        return context.contentResolver.query(C.CONTENT_URI,arrayOf(C._ID,C.CALENDAR_DISPLAY_NAME,C.ACCOUNT_NAME),
            "${C.ACCOUNT_TYPE}=? AND ${C.IS_PRIMARY}=1 AND ${C.CALENDAR_ACCESS_LEVEL}>=? AND ${C.SYNC_EVENTS}=1",arrayOf("com.google",C.CAL_ACCESS_CONTRIBUTOR.toString()),null)?.use {cursor->
            buildList {while(cursor.moveToNext())add(AlertCalendarChoice(cursor.getLong(0),cursor.getString(1),cursor.getString(2)))}
        }.orEmpty()
    }
    private fun marker(row:AgentAlert)="pneu://alert/${row.peerId}/${row.id}"
    private fun retained(row:AgentAlert):Long?=context.contentResolver.query(CalendarContract.Events.CONTENT_URI,arrayOf(CalendarContract.Events._ID),"${CalendarContract.Events.CUSTOM_APP_PACKAGE}=? AND ${CalendarContract.Events.CUSTOM_APP_URI}=? AND ${CalendarContract.Events.DELETED}=0",arrayOf(context.packageName,marker(row)),null)?.use {if(it.moveToFirst())it.getLong(0)else null}
    fun save(row:AgentAlert,calendarId:Long,keepDay:Boolean=false):String {
        val payload=JsonParser.parseString(row.payload).asJsonObject;val now=ZonedDateTime.now()
        val day=if(keepDay && row.calendarDay.isNotEmpty())LocalDate.parse(row.calendarDay) else alertCalendarDay(now.toLocalDate(),now.toLocalTime(),payload["due"]?.asString)
        val project=listOfNotNull(payload["emoji"]?.asString,payload["project"].asString).joinToString(" ")
        val header=project+(payload["thread"]?.asString?.let {" · $it"} ?: "")
        val title="$project: ${payload["line2"]?.asString ?: payload["line1"].asString}".let {if(it.codePointCount(0,it.length)>80)it.substring(0,it.offsetByCodePoints(0,79))+"…" else it}
        val v=ContentValues().apply {
            put(CalendarContract.Events.CUSTOM_APP_PACKAGE,context.packageName);put(CalendarContract.Events.CUSTOM_APP_URI,marker(row))
            put(CalendarContract.Events.CALENDAR_ID,calendarId);put(CalendarContract.Events.TITLE,title)
            put(CalendarContract.Events.DESCRIPTION,listOfNotNull(header,payload["line1"].asString,payload["line2"]?.asString,"Pneu · ${row.computer} · ${Instant.ofEpochMilli(row.receivedAt).atZone(ZoneId.systemDefault())}","Pneu alert ${row.id}").joinToString("\n"))
            put(CalendarContract.Events.DTSTART,day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            put(CalendarContract.Events.DTEND,day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            put(CalendarContract.Events.ALL_DAY,1);put(CalendarContract.Events.EVENT_TIMEZONE,"UTC");put(CalendarContract.Events.HAS_ALARM,0)
        }
        row.eventId=retained(row) ?: 0L
        if(row.eventId>0)check(context.contentResolver.update(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI,row.eventId),v,null,null)==1)
        else row.eventId=ContentUris.parseId(requireNotNull(context.contentResolver.insert(CalendarContract.Events.CONTENT_URI,v)))
        return day.toString()
    }
    fun remove(row:AgentAlert) {
        row.eventId=retained(row) ?: 0L
        if(row.eventId>0){context.contentResolver.delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI,row.eventId),null,null);row.eventId=0}
    }
}
