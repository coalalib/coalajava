package com.ndmsystems.coala

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

private const val RACE_BUDGET_MS = 2_000L
private const val RACE_MAX_TURNS = 200_000

/**
 * Runs [action] over and over while [interference] runs over and over on another thread, until
 * [action] throws or the budget runs out, and returns what [action] threw, or null.
 *
 * For races whose window is a few instructions wide: nothing can hold one side inside it, so the
 * two sides are run against each other until one lands there. A broken [action] fails within
 * milliseconds; a sound one costs the whole budget. Both sides' turns are capped as well, because
 * some interference leaves garbage behind on every turn: an ExpiringMap put schedules an expiry
 * task, and the remove only cancels it, so it stays queued for the handler's whole lifetime.
 */
internal fun raceUntilFailure(interference: () -> Unit, action: () -> Unit): Throwable? {
    val stop = AtomicBoolean(false)
    val interferenceFailure = AtomicReference<Throwable>()
    val other = thread(name = "race-interference") {
        try {
            var turns = 0
            while (!stop.get() && turns++ < RACE_MAX_TURNS) interference()
        } catch (failure: Throwable) {
            interferenceFailure.set(failure)
        }
    }
    var actionFailure: Throwable? = null
    try {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RACE_BUDGET_MS)
        var turns = 0
        // Racing a side that has stopped proves nothing, so the action stops with it.
        while (actionFailure == null && other.isAlive && System.nanoTime() < deadline && turns++ < RACE_MAX_TURNS) {
            try {
                action()
            } catch (failure: Throwable) {
                actionFailure = failure
            }
        }
    } finally {
        stop.set(true)
        other.join()
    }
    // A dead interference thread would leave the action racing nobody, and pass for that reason.
    interferenceFailure.get()?.let { failure ->
        throw AssertionError("The interfering side failed", failure).apply { actionFailure?.let(::addSuppressed) }
    }
    return actionFailure
}
