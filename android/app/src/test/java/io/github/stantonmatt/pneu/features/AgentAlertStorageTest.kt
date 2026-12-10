package io.github.stantonmatt.pneu.features

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import io.github.stantonmatt.pneu.data.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class,manifest=Config.NONE)
class AgentAlertStorageTest {
    @Test fun migrationThirteenToFourteenAndStateSurvivesReopen()=runBlocking<Unit>(Dispatchers.IO) {
        val context=RuntimeEnvironment.getApplication();val name="agent-alert-migration.db";context.deleteDatabase(name)
        fun open()=Room.databaseBuilder(context,QueueDatabase::class.java,name).addMigrations(QueueMigrations.agentAlerts, QueueMigrations.agentAlertRecovery, QueueMigrations.agentAlertQueueOrder).build()
        try {
            val first=open();first.queue().insert(Outgoing().apply {mediaId="existing";peerId="pc";transferId="transfer"})
            first.close()
            SQLiteDatabase.openDatabase(context.getDatabasePath(name).absolutePath,null,SQLiteDatabase.OPEN_READWRITE).use {db->db.execSQL("DROP TABLE agent_alerts");db.version=13}
            val second=open()
            assertNotNull(second.queue().delivery("existing","pc"))
            second.agentAlerts().save(AgentAlert().apply {id="alert";peerId="pc";state="snoozed";nextAt=12345;expiry=999999;eventId=55;calendarDay="2026-12-10";waitedSleep=true})
            second.close()
            val third=open()
            try {val row=third.agentAlerts().find("pc","alert");assertEquals("snoozed",row.state);assertEquals(12345L,row.nextAt);assertEquals(55L,row.eventId);assertTrue(row.waitedSleep)}finally{third.close()}
        }finally {context.deleteDatabase(name)}
    }
    @Test fun migrationFourteenRetainsExistingAlertAndAddsRecoveryDefaults()=runBlocking<Unit>(Dispatchers.IO) {
        val c=RuntimeEnvironment.getApplication();val name="alert-v14.db";c.deleteDatabase(name)
        fun open()=Room.databaseBuilder(c,QueueDatabase::class.java,name).addMigrations(QueueMigrations.agentAlertRecovery, QueueMigrations.agentAlertQueueOrder).build()
        try {
            open().also {
                it.agentAlerts().save(AgentAlert().apply {id="kept";peerId="pc";state="done";eventId=42})
                it.agentAlerts().save(AgentAlert().apply {id="snoozed";peerId="pc";state="snoozed";receivedAt=1000;nextAt=301000})
                it.close()
            }
            SQLiteDatabase.openDatabase(c.getDatabasePath(name).absolutePath,null,SQLiteDatabase.OPEN_READWRITE).use {db->
                db.execSQL("ALTER TABLE agent_alerts RENAME TO new_alerts")
                db.execSQL("CREATE TABLE agent_alerts(peerId TEXT NOT NULL,id TEXT NOT NULL,computer TEXT NOT NULL,payload TEXT NOT NULL,state TEXT NOT NULL,calendarDay TEXT NOT NULL,receivedAt INTEGER NOT NULL,expiry INTEGER NOT NULL,nextAt INTEGER NOT NULL,eventId INTEGER NOT NULL,waitedSleep INTEGER NOT NULL,PRIMARY KEY(peerId,id))")
                db.execSQL("INSERT INTO agent_alerts SELECT peerId,id,computer,payload,state,calendarDay,receivedAt,expiry,nextAt,eventId,waitedSleep FROM new_alerts")
                db.execSQL("DROP TABLE new_alerts");db.version=14
            }
            open().also {db->try {
                val row=db.agentAlerts().find("pc","kept")
                assertEquals("done",row.state);assertEquals(42L,row.eventId);assertEquals(0L,row.observedRevision);assertTrue(row.finishedAt>0)
                assertEquals(301000L,db.agentAlerts().find("pc","snoozed").queuedAt)
            }finally{db.close()}}
        }finally{c.deleteDatabase(name)}
    }
    @Test fun retentionKeepsPendingAndOutstandingCalendarCleanup()=runBlocking<Unit>(Dispatchers.IO) {
        val c=RuntimeEnvironment.getApplication()
        val db=Room.inMemoryDatabaseBuilder(c,QueueDatabase::class.java).build()
        try {
            val dao=db.agentAlerts()
            for((id,state,event,pending) in listOf(
                listOf("old","done",0L,false),listOf("withdrawn","withdrawn",0L,false),
                listOf("pending","snoozed",0L,false),listOf("calendar","calendar",1L,false),
                listOf("cleanup","done",1L,false),listOf("update","done",0L,true))) {
                dao.save(AgentAlert().apply {this.id=id as String;this.state=state as String;eventId=event as Long;calendarPending=pending as Boolean;finishedAt=1})
            }
            dao.prune(100)
            assertEquals(setOf("pending","calendar","cleanup","update"),dao.all().map {it.id}.toSet())
        }finally{db.close()}
    }

}
