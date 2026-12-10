package io.github.stantonmatt.pneu.data;
import androidx.annotation.NonNull;
import androidx.room.*;
@Entity(tableName="agent_alerts",primaryKeys={"peerId","id"})
public class AgentAlert {
    @NonNull public String peerId="";
    @NonNull public String id="";
    @NonNull public String computer="";
    @NonNull public String payload="";
    @NonNull public String state="queued";
    @NonNull public String calendarDay="";
    public long receivedAt;
    @ColumnInfo(defaultValue="0") public long queuedAt;
    public long expiry;
    public long nextAt;
    public long eventId;
    public boolean waitedSleep;
    @ColumnInfo(defaultValue="0") public long observedRevision;
    @ColumnInfo(defaultValue="0") public long stateSeq;
    @ColumnInfo(defaultValue="0") public long finishedAt;
    @ColumnInfo(defaultValue="0") public boolean calendarPending;
}
