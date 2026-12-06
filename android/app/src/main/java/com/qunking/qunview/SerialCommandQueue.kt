package com.qunking.qunview

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs asynchronous commands in arrival order.
 *
 * The dispatcher must invoke its completion callback when the command has
 * finished (or failed), so a later command cannot overlap it.
 */
internal class SerialCommandQueue<T>(
    private val maxQueued: Int,
    private val dispatch: (T, () -> Unit) -> Unit
) {
    private val lock = Any()
    private val pending = ArrayDeque<T>()
    private var commandInFlight = false

    init {
        require(maxQueued > 0) { "maxQueued must be positive" }
    }

    fun enqueue(command: T): Boolean {
        synchronized(lock) {
            if (pending.size >= maxQueued) return false
            pending.addLast(command)
        }
        dispatchNext()
        return true
    }

    fun removePending(predicate: (T) -> Boolean) {
        synchronized(lock) {
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                if (predicate(iterator.next())) iterator.remove()
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            pending.clear()
        }
    }

    private fun dispatchNext() {
        val next = synchronized(lock) {
            if (commandInFlight || pending.isEmpty()) {
                null
            } else {
                commandInFlight = true
                pending.removeFirst()
            }
        } ?: return

        val completed = AtomicBoolean(false)
        val finish = {
            if (completed.compareAndSet(false, true)) {
                synchronized(lock) { commandInFlight = false }
                dispatchNext()
            }
        }

        try {
            dispatch(next, finish)
        } catch (_: Exception) {
            finish()
        }
    }
}
