package io.github.stantonmatt.pneu.data;
import androidx.room.*;
import java.util.List;
@Dao public interface AgentAlertDao {
    @Query("SELECT * FROM agent_alerts ORDER BY receivedAt,peerId,id") List<AgentAlert> all();
    @Query("SELECT * FROM agent_alerts WHERE peerId=:peer AND id=:id") AgentAlert find(String peer,String id);
    @Insert(onConflict=OnConflictStrategy.REPLACE) void save(AgentAlert row);
    @Query("DELETE FROM agent_alerts WHERE state IN ('done','withdrawn','expired') AND finishedAt>0 AND finishedAt<:before AND eventId=0 AND calendarPending=0") void prune(long before);
    @Query("DELETE FROM agent_alerts WHERE peerId=:peer") void forget(String peer);
}
