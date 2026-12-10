package io.github.stantonmatt.pneu.features

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import kotlinx.coroutines.async
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AgentAlertDoneUndoTest {
    @Test fun historyDetailOffersDoneAndUndoForExactlyFourSeconds()=runTest {
        val host=SnackbarHostState()
        val action=async {offerAgentAlertUndo(host,"Hecho","Deshacer")}
        runCurrent()
        val data=requireNotNull(host.currentSnackbarData)
        assertEquals("Hecho",data.visuals.message)
        assertEquals("Deshacer",data.visuals.actionLabel)
        assertEquals(SnackbarDuration.Indefinite,data.visuals.duration)
        advanceTimeBy(3999);runCurrent();assertNotNull(host.currentSnackbarData);assertFalse(action.isCompleted)
        advanceTimeBy(1);runCurrent();assertFalse(action.await());assertNull(host.currentSnackbarData)
    }
    @Test fun historyDetailUndoActionIsAcceptedBeforeDeadline()=runTest {
        val host=SnackbarHostState()
        val action=async {offerAgentAlertUndo(host,"Hecho","Deshacer")}
        runCurrent();advanceTimeBy(2000);requireNotNull(host.currentSnackbarData).performAction()
        runCurrent();assertTrue(action.await());assertNull(host.currentSnackbarData)
    }
}
