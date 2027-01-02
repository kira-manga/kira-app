import Foundation
import XCTest

final class IosBackgroundLifecycleTests: XCTestCase {
    func testContinuedTaskSubmitCoalescesAndRollsBackOnFailure() {
        let state = ContinuedTaskLifecycleState()
        XCTAssertFalse(state.isActive)
        XCTAssertFalse(state.isRunning)

        XCTAssertTrue(state.tryBeginSubmit())
        XCTAssertTrue(state.isActive)
        XCTAssertFalse(state.tryBeginSubmit(), "second concurrent submit must coalesce")

        state.rollbackFailedSubmit()
        XCTAssertFalse(state.isActive)
        XCTAssertTrue(state.tryBeginSubmit(), "failed submit rollback reopens submissions")
    }

    func testWillEnterForegroundNeverClearsActiveLatchWhileTaskIsRunning() {
        let state = ContinuedTaskLifecycleState()
        XCTAssertTrue(state.tryBeginSubmit())
        state.markEnteredBackground()
        // BGTaskScheduler invokes handleContinuedTask on a background queue; marking started
        // synchronously ensures willEnterForeground on main cannot race ahead and clear `isActive`.
        state.markTaskStarted()
        XCTAssertTrue(state.isRunning)

        state.handleWillEnterForeground()
        XCTAssertTrue(state.isActive, "active latch must remain set while continued task executes")
        XCTAssertTrue(state.isRunning)
        XCTAssertFalse(state.tryBeginSubmit())

        state.markTaskFinished()
        XCTAssertFalse(state.isRunning)
        XCTAssertFalse(state.isActive)
        XCTAssertTrue(state.tryBeginSubmit())
    }

    func testWillEnterForegroundClearsStuckSubmitLatchWhenTaskNeverStarted() {
        let state = ContinuedTaskLifecycleState()
        XCTAssertTrue(state.tryBeginSubmit())
        // Foreground-only return (e.g. Control Center dismissal without backgrounding) preserves latch.
        state.handleWillEnterForeground()
        XCTAssertTrue(state.isActive)

        // Real background -> foreground without task ever starting resets the stuck latch.
        state.markEnteredBackground()
        state.handleWillEnterForeground()
        XCTAssertFalse(state.isActive)
        XCTAssertFalse(state.isRunning)
        XCTAssertTrue(state.tryBeginSubmit())
    }

    func testRollbackFailedSubmitPreservesActiveLatchWhenTaskIsRunning() {
        let state = ContinuedTaskLifecycleState()
        state.markTaskStarted()
        state.rollbackFailedSubmit()
        XCTAssertTrue(state.isActive)
        XCTAssertTrue(state.isRunning)
        state.markTaskFinished()
        XCTAssertFalse(state.isActive)
        XCTAssertFalse(state.isRunning)
    }

    func testConcurrentStartAndForegroundTransitionsNeverCorruptRunningState() {
        let state = ContinuedTaskLifecycleState()
        let group = DispatchGroup()
        let iterations = 200

        for _ in 0..<iterations {
            state.markEnteredBackground()
            group.enter()
            DispatchQueue.global(qos: .userInitiated).async {
                state.markTaskStarted()
                state.handleWillEnterForeground()
                XCTAssertTrue(state.isActive)
                state.markTaskFinished()
                group.leave()
            }
            group.enter()
            DispatchQueue.global(qos: .utility).async {
                state.handleWillEnterForeground()
                group.leave()
            }
        }

        XCTAssertEqual(group.wait(timeout: .now() + 5), .success)
        XCTAssertFalse(state.isRunning)
    }

    func testBackgroundTaskCompletionGateEnforcesSingleCompletionAndExpirationPriority() {
        let gate = BackgroundTaskCompletionGate()
        XCTAssertFalse(gate.isExpired)
        XCTAssertTrue(gate.markExpired())
        XCTAssertTrue(gate.isExpired)
        XCTAssertFalse(gate.markExpired(), "expiration fires at most once")

        // Normal completion observing isExpired skips completing; expiration unwind claims completion.
        XCTAssertTrue(gate.claimCompletion())
        XCTAssertFalse(gate.claimCompletion(), "setTaskCompleted must never fire twice")
    }

    func testBackgroundTaskCompletionGateIgnoresLateExpirationAfterCompletion() {
        let gate = BackgroundTaskCompletionGate()
        XCTAssertTrue(gate.claimCompletion())
        XCTAssertFalse(gate.markExpired(), "expiration after completion must be ignored")
        XCTAssertFalse(gate.isExpired)
        XCTAssertFalse(gate.claimCompletion())
    }
}
