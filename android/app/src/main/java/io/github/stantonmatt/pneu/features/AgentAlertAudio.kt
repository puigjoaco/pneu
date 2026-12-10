package io.github.stantonmatt.pneu.features

import android.app.NotificationManager
import android.content.Context
import android.media.*
import android.os.*
import android.util.Base64
import io.github.stantonmatt.pneu.R

/** Alarm stream is global. Separate owners/journals cooperate instead of nesting volume changes. */
internal object AlarmAudioOwner {
    private var owner:Any?=null
    private var stop:(()->Unit)?=null
    @Synchronized fun take(token:Any,release:()->Unit){if(owner!==token)stop?.invoke();owner=token;stop=release}
    @Synchronized fun release(token:Any){if(owner===token){owner=null;stop=null}}
}
internal class AgentAlertAudio(private val context:Context,private val preempted:()->Unit={}) {
    private val journal=context.getSharedPreferences("agent-alert-volume",Context.MODE_PRIVATE)
    private val audio=context.getSystemService(AudioManager::class.java)
    private val nm=context.getSystemService(NotificationManager::class.java)
    private var player:MediaPlayer?=null
    private var wake:PowerManager.WakeLock?=null
    private val vibrator=context.getSystemService(VibratorManager::class.java).defaultVibrator
    val playing get()=player?.isPlaying==true
    fun start() {
        AlarmAudioOwner.take(this){stop();preempted()}
        check(restore(context))
        val edit=journal.edit().putInt("volume",audio.getStreamVolume(AudioManager.STREAM_ALARM))
        if(nm.isNotificationPolicyAccessGranted && AgentAlertDnd.canManageGlobal(context)) {
            val parcel=Parcel.obtain()
            try {nm.notificationPolicy.writeToParcel(parcel,0);edit.putString("policy",Base64.encodeToString(parcel.marshall(),Base64.NO_WRAP)).putInt("filter",nm.currentInterruptionFilter)}finally{parcel.recycle()}
        }
        check(edit.commit())
        if(nm.isNotificationPolicyAccessGranted && AgentAlertDnd.canManageGlobal(context)) {
            val p=nm.notificationPolicy
            @Suppress("DEPRECATION")
            nm.setNotificationPolicy(NotificationManager.Policy(p.priorityCategories or NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS,p.priorityCallSenders,p.priorityMessageSenders,p.suppressedVisualEffects,p.priorityConversationSenders))
            if(nm.currentInterruptionFilter==NotificationManager.INTERRUPTION_FILTER_NONE)nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        }
        audio.setStreamVolume(AudioManager.STREAM_ALARM,audio.getStreamMaxVolume(AudioManager.STREAM_ALARM),0)
        player=MediaPlayer.create(context,R.raw.agent_alert,AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),0).apply {isLooping=true;setVolume(1f,1f);start()}
        check(playing)
        vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0,700,400),0),VibrationAttributes.Builder().setUsage(VibrationAttributes.USAGE_ALARM).build())
        wake=context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"pneu:agent-alert").apply {acquire(65_000)}
    }
    fun stop() {
        val owned=player!=null || wake!=null || journal.contains("volume")
        runCatching {player?.stop();player?.release()};player=null
        if(owned)vibrator.cancel()
        wake?.takeIf {it.isHeld}?.release();wake=null
        restore(context);AlarmAudioOwner.release(this)
    }
    companion object {
        fun restore(context:Context):Boolean=runCatching {
            val p=context.getSharedPreferences("agent-alert-volume",Context.MODE_PRIVATE)
            if(p.contains("volume"))context.getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_ALARM,p.getInt("volume",0),0)
            val nm=context.getSystemService(NotificationManager::class.java)
            if(p.contains("policy")) {
                check(nm.isNotificationPolicyAccessGranted && AgentAlertDnd.canManageGlobal(context))
                val bytes=Base64.decode(p.getString("policy",null),Base64.NO_WRAP);val parcel=Parcel.obtain()
                try {parcel.unmarshall(bytes,0,bytes.size);parcel.setDataPosition(0);nm.setNotificationPolicy(NotificationManager.Policy.CREATOR.createFromParcel(parcel));nm.setInterruptionFilter(p.getInt("filter",NotificationManager.INTERRUPTION_FILTER_ALL))}finally{parcel.recycle()}
            }
            check(p.edit().clear().commit());true
        }.getOrDefault(false)
    }
}
