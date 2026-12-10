package io.github.stantonmatt.pneu.features

import org.junit.Assert.*
import org.junit.Test

class AgentAlertAudioOwnerTest {
    @Test fun modernPcCompanionsMustNotCreateImplicitDndRulesDuringRestoration() {
        assertTrue(globalDndPolicyAvailable(34,emptyList()))
        assertFalse(globalDndPolicyAvailable(35,emptyList()))
        assertFalse(globalDndPolicyAvailable(37,listOf(android.companion.AssociationRequest.DEVICE_PROFILE_COMPUTER)))
        assertTrue(globalDndPolicyAvailable(37,listOf(android.companion.AssociationRequest.DEVICE_PROFILE_WATCH)))
    }
    @Test fun preemptionRestoresPriorOwnerBeforeNewOwnerAndOldReleaseCannotCancelNew() {
        val ring=Any();val alert=Any();val events=mutableListOf<String>()
        try {
            AlarmAudioOwner.take(ring){events.add("ring stopped");AlarmAudioOwner.release(ring)}
            AlarmAudioOwner.take(alert){events.add("alert stopped");AlarmAudioOwner.release(alert)}
            assertEquals(listOf("ring stopped"),events)
            AlarmAudioOwner.release(ring)
            AlarmAudioOwner.take(alert){events.add("alert stopped");AlarmAudioOwner.release(alert)}
            assertEquals(listOf("ring stopped"),events)
            AlarmAudioOwner.take(ring){events.add("ring stopped again")}
            assertEquals(listOf("ring stopped","alert stopped"),events)
        }finally{AlarmAudioOwner.release(ring);AlarmAudioOwner.release(alert)}
    }
}
