package com.qunking.qunview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SerialCommandQueueTest {
    @Test
    fun commandsRunInArrivalOrderAndNeverOverlap() {
        val dispatched = mutableListOf<Int>()
        val completions = ArrayDeque<() -> Unit>()
        val queue = SerialCommandQueue<Int>(8) { command, done ->
            dispatched.add(command)
            completions.addLast(done)
        }

        assertTrue(queue.enqueue(1))
        assertTrue(queue.enqueue(2))
        assertTrue(queue.enqueue(3))
        assertEquals(listOf(1), dispatched)

        completions.removeFirst().invoke()
        assertEquals(listOf(1, 2), dispatched)
        completions.removeFirst().invoke()
        assertEquals(listOf(1, 2, 3), dispatched)
        completions.removeFirst().invoke()
    }

    @Test
    fun queueRejectsCommandsWhenPendingLimitIsReached() {
        val completions = ArrayDeque<() -> Unit>()
        val queue = SerialCommandQueue<Int>(2) { _, done -> completions.addLast(done) }

        assertTrue(queue.enqueue(1))
        assertTrue(queue.enqueue(2))
        assertTrue(queue.enqueue(3))
        assertFalse(queue.enqueue(4))
    }

    @Test
    fun pendingCommandsCanBeRemovedForOneViewerOrCleared() {
        val dispatched = mutableListOf<String>()
        val completions = ArrayDeque<() -> Unit>()
        val queue = SerialCommandQueue<Pair<String, Int>>(8) { command, done ->
            dispatched.add("${command.first}:${command.second}")
            completions.addLast(done)
        }

        queue.enqueue("viewer-a" to 1)
        queue.enqueue("viewer-b" to 2)
        queue.enqueue("viewer-a" to 3)
        queue.removePending { it.first == "viewer-a" }

        completions.removeFirst().invoke()
        assertEquals(listOf("viewer-a:1", "viewer-b:2"), dispatched)
        completions.removeFirst().invoke()
        queue.enqueue("viewer-c" to 4)
        queue.enqueue("viewer-d" to 5)
        queue.clear()
        completions.removeFirst().invoke()
        assertEquals(listOf("viewer-a:1", "viewer-b:2", "viewer-c:4"), dispatched)
    }
}
