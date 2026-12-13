package ltd.aibit.candywake.schedule

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ScheduleExitGateTest {
    @Test fun exitWaitsForBothSidesOfHandoffAndEveryDevice() = runBlocking {
        var exits = 0
        ScheduleExitGate.begin() // received, before service startup
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            ScheduleExitGate.whenIdle { exits++ }
        }
        ScheduleExitGate.begin() // service handling the first device
        ScheduleExitGate.begin() // second receiver
        ScheduleExitGate.end()
        ScheduleExitGate.end()
        yield()
        assertEquals(0, exits)
        ScheduleExitGate.end()
        withTimeout(2000) { waiting.join() }
        assertEquals(1, exits)
    }

    @Test fun cancellationInvalidatesWaitingExitAndNewWorkWinsOnResume() = runBlocking {
        var exits = 0
        ScheduleExitGate.begin()
        val stale = launch(start = CoroutineStart.UNDISPATCHED) {
            ScheduleExitGate.whenIdle { exits++ }
        }
        val current = launch(start = CoroutineStart.UNDISPATCHED) {
            ScheduleExitGate.whenIdle { exits++ }
        }
        ScheduleExitGate.end()
        ScheduleExitGate.begin() // new delivery before either waiter resumes
        stale.cancelAndJoin()
        yield()
        assertEquals(0, exits)
        ScheduleExitGate.end()
        withTimeout(2000) { current.join() }
        assertEquals(1, exits)
    }
}
