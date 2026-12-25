package io.github.stantonmatt.pneu.connection

import android.app.AlarmManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** The wait between dials. Coroutine delays stop while the processor sleeps, so alarms also
 * end it on the real clock. A computer that just left may wake the phone at every step; one
 * that stays off is only tried while something else keeps the phone awake, or every 15 min.
 * Every dial has a waking alarm armed: the processor can interrupt it by falling asleep. */
internal class RedialAlarm(context:Context) {
    private val alarms=context.getSystemService(AlarmManager::class.java)
    private val processor=context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"pneu:redial").apply {setReferenceCounted(false)}
    private val rang=Channel<Unit>(Channel.CONFLATED)
    private val passing=AlarmManager.OnAlarmListener {rang.trySend(Unit)}
    private val waking=AlarmManager.OnAlarmListener {hold();rang.trySend(Unit)}
    private var wakeUntil=0L
    /** A link that worked, or a network that changed, is worth waking for during [millis]. */
    fun expect(millis:Long) {wakeUntil=maxOf(wakeUntil,SystemClock.elapsedRealtime()+millis)}
    /** Keeps the processor for one dial, or for closing a lost link, until the next wait. */
    fun hold() {processor.acquire(SWEEP)}
    /** The dial that follows has no wait before it, which would have armed its alarm. */
    fun dial(millis:Long) {expect(millis);hold();arm(AlarmManager.ELAPSED_REALTIME_WAKEUP,SWEEP,waking)}
    // Arming a listener again replaces its previous alarm.
    private fun arm(type:Int,delay:Long,alarm:AlarmManager.OnAlarmListener)=
        alarms.setExact(type,SystemClock.elapsedRealtime()+delay,TAG,alarm,null)
    /** Returns true if [kick] ended the wait early; that dial is held like the alarm's. */
    suspend fun wait(millis:Long,kick:ReceiveChannel<Unit>):Boolean {
        val recent=SystemClock.elapsedRealtime()<wakeUntil
        rang.tryReceive()
        arm(AlarmManager.ELAPSED_REALTIME_WAKEUP,if(recent)millis else maxOf(millis,RARELY),waking)
        if(!recent)arm(AlarmManager.ELAPSED_REALTIME,millis,passing)
        // Only now may the processor sleep.
        if(processor.isHeld)processor.release()
        try {
            // An awake phone tries a recent computer more often than it would wake up for it.
            return withTimeoutOrNull(if(recent)minOf(millis,AWAKE) else millis) {
                select {kick.onReceive {hold();true};rang.onReceive {false}}
            }==true
        } finally {
            if(!recent)alarms.cancel(passing)
            arm(AlarmManager.ELAPSED_REALTIME_WAKEUP,if(recent)SWEEP else RARELY,waking)
        }
    }
    /** The link works: stay up only for what the computer was holding. */
    fun linked() {alarms.cancel(waking);processor.acquire(10_000)}
    fun stop() {alarms.cancel(waking);if(processor.isHeld)processor.release()}
    companion object {
        const val RECENT=600_000L
        const val RARELY=900_000L
        const val AWAKE=15_000L
        /** Longer than trying every saved address; the next wait releases the lock sooner. */
        const val SWEEP=60_000L
        private const val TAG="pneu:redial"
    }
}
