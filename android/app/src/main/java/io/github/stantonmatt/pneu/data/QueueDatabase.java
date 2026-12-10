package io.github.stantonmatt.pneu.data;
import androidx.room.Database;
import androidx.room.RoomDatabase;
@Database(entities = {AgentAlert.class, Artifact.class, Delivery.class, Receipt.class, ClipboardClock.class, OutboundClock.class, MediaSeen.class, PeerOutboundClock.class, PendingMediaAdmission.class, ReceivedFile.class, PendingCancel.class}, views={Outgoing.class}, version = 16, exportSchema = false)
public abstract class QueueDatabase extends RoomDatabase { public abstract QueueDao queue(); public abstract AgentAlertDao agentAlerts(); }
