package io.github.stantonmatt.pneu.features

import android.companion.AssociationRequest
import android.companion.CompanionDeviceManager
import android.content.Context
import android.os.Build

/** API 35+ ordinary PC companions cannot change global Zen. Never create a persistent
 * implicit Zen rule while pretending to restore the user's global policy.
 * See NotificationManager.setNotificationPolicy and AOSP canManageGlobalZenPolicy. */
internal object AgentAlertDnd {
    fun canManageGlobal(context:Context):Boolean {
        if(Build.VERSION.SDK_INT<35)return true
        val profiles=runCatching {context.getSystemService(CompanionDeviceManager::class.java)?.myAssociations.orEmpty().mapNotNull {it.deviceProfile}}.getOrDefault(emptyList())
        return globalDndPolicyAvailable(Build.VERSION.SDK_INT,profiles)
    }
}
internal fun globalDndPolicyAvailable(sdk:Int,profiles:List<String>)=sdk<35 || profiles.any {
    it==AssociationRequest.DEVICE_PROFILE_WATCH || it==AssociationRequest.DEVICE_PROFILE_AUTOMOTIVE_PROJECTION
}
