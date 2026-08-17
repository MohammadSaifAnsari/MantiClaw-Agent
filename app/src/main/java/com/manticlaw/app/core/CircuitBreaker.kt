package com.manticlaw.app.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Circuit breaker pattern implementation for protecting against cascading failures.
 *
 * Three states:
 *   - CLOSED: normal operation, requests pass through
 *   - OPEN: failures exceeded threshold, requests fail fast without execution
 *   - HALF_OPEN: after reset timeout, allow ONE probe request to test recovery
 *
 * Usage:
 * ```kotlin
 * val breaker = CircuitBreaker(failureThreshold = 5, resetTimeoutMs = 60_000)
 * val result = breaker.execute { riskyOperation() }
 * ```
 *
 * When OPEN, [execute] throws [CircuitBreakerOpenException] immediately without
 * calling the block, allowing the caller to fall back or fail fast instead of
 * piling up requests on an already-failing service.
 */
class CircuitBreaker(
    private val failureThreshold: Int = 5,
    private val resetTimeoutMs: Long = 60_000L,
) {
    enum class State { CLOSED, OPEN, HALF_OPEN }

    private val state = AtomicReference(State.CLOSED)
    private val failureCount = AtomicInteger(0)
    private val lastFailureTime = AtomicReference(0L)
    private val mutex = Mutex()

    /**
     * Execute [block] with circuit breaker protection.
     *
     * @throws CircuitBreakerOpenException if the breaker is OPEN and reset timeout
     *         has not elapsed
     */
    suspend fun <T> execute(block: suspend () -> T): T {
        mutex.withLock {
            val currentState = state.get()
            when (currentState) {
                State.OPEN -> {
                    val elapsed = System.currentTimeMillis() - lastFailureTime.get()
                    if (elapsed >= resetTimeoutMs) {
                        // Transition to HALF_OPEN to probe recovery
                        state.set(State.HALF_OPEN)
                    } else {
                        throw CircuitBreakerOpenException(
                            "Circuit breaker is OPEN. ${resetTimeoutMs - elapsed}ms until retry."
                        )
                    }
                }
                State.HALF_OPEN -> {
                    // Reject concurrent callers while single probe is in flight
                    throw CircuitBreakerOpenException("Circuit breaker is HALF_OPEN (probe in progress).")
                }
                State.CLOSED -> {
                    // Normal operation
                }
            }
        }

        return try {
            val result = block()
            onSuccess()
            result
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) {
                // Caller cancellation is not a service failure (e.g. a
                // withTimeout around the call). Tripping the breaker here
                // would re-arm fail-fast for a whole reset window after a
                // benign timeout, so cancellation leaves the state alone.
            } else {
                onFailure()
            }
            throw e
        }
    }

    private suspend fun onSuccess() {
        mutex.withLock {
            // Successful request: reset to CLOSED — but never force an OPEN
            // breaker closed: a request that started while CLOSED may
            // complete after concurrent failures legitimately tripped it,
            // and resetting here would mask that trip.
            if (state.get() != State.OPEN) {
                state.set(State.CLOSED)
                failureCount.set(0)
            }
        }
    }

    private suspend fun onFailure() {
        mutex.withLock {
            val count = failureCount.incrementAndGet()
            lastFailureTime.set(System.currentTimeMillis())

            when (state.get()) {
                State.HALF_OPEN -> {
                    // Probe failed, return to OPEN
                    state.set(State.OPEN)
                }
                State.CLOSED -> {
                    if (count >= failureThreshold) {
                        state.set(State.OPEN)
                    }
                }
                State.OPEN -> {
                    // Should not happen, but handle defensively
                }
            }
        }
    }

    /** Get current state (for monitoring/debugging). */
    fun getState(): State = state.get()

    /** Get current failure count (for monitoring/debugging). */
    fun getFailureCount(): Int = failureCount.get()

    /** Manually reset the circuit breaker to CLOSED state. */
    suspend fun reset() {
        mutex.withLock {
            state.set(State.CLOSED)
            failureCount.set(0)
            lastFailureTime.set(0L)
        }
    }
}

/**
 * Thrown when the circuit breaker is OPEN and the reset timeout has not elapsed.
 * Callers can catch this to implement fallback behavior (e.g., use cached data,
 * show offline message, route to local model).
 */
class CircuitBreakerOpenException(message: String) : Exception(message)
