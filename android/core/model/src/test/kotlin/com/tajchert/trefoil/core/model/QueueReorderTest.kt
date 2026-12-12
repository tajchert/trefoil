package com.tajchert.trefoil.core.model

import org.junit.Test
import org.junit.Assert.assertEquals

class QueueReorderTest {
    private fun queue(n: Int) = (1..n).map { QueuedMessage("q-$it", "m-$it", "t$it") }

    @Test fun fewerThanTwoRowsCannotMove() {
        assertEquals(QueuedMoves.None, queuedRunMoves(emptyList(), 0))
        assertEquals(QueuedMoves.None, queuedRunMoves(queue(1), 0))
        assertEquals(QueuedMoves.None, queuedRunMoves(queue(3), 3))
    }

    @Test fun firstRowOnlyMovesDownPastItsSuccessor() {
        assertEquals(QueuedMoves(null, QueuedMove("q-3")), queuedRunMoves(queue(3), 0))
        assertEquals(QueuedMoves(null, QueuedMove(null)), queuedRunMoves(queue(2), 0))
    }

    @Test fun middleRowMovesBothWays() {
        assertEquals(QueuedMoves(QueuedMove("q-1"), QueuedMove(null)), queuedRunMoves(queue(3), 1))
    }

    @Test fun lastRowOnlyMovesUp() {
        assertEquals(QueuedMoves(QueuedMove("q-2"), null), queuedRunMoves(queue(3), 2))
    }
}
