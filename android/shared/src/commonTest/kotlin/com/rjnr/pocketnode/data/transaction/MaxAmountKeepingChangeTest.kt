package com.rjnr.pocketnode.data.transaction

import com.rjnr.pocketnode.data.gateway.models.Cell
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.validation.NetworkValidator
import com.rjnr.pocketnode.data.wallet.AddressUtils
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The "send at most X" figure behind the Amount not possible message: the
 * largest amount whose change is still a whole cell, answered by the same
 * planning the build uses.
 */
class MaxAmountKeepingChangeTest {
    private val builder = TransactionBuilder(NetworkValidator())
    private val source = Script(Script.SECP256K1_CODE_HASH, "type", "0x" + "aa".repeat(20))
    private val other = source.copy(args = "0x" + "bb".repeat(20))
    private val to = AddressUtils.encode(other, NetworkType.TESTNET)
    private val min = TransactionBuilder.MIN_CELL_CAPACITY

    private fun cell(id: Int, capacity: Long) = Cell(
        OutPoint("0x" + id.toString(16).padStart(64, '0'), "0x0"),
        "0x${capacity.toString(16)}", "0x1", source, data = "0x",
    )

    private fun plan(amount: Long, cells: List<Cell>) =
        builder.planTransfer(listOf(RecipientOutput(to, amount)), cells)

    @Test fun singleCellAnswerKeepsAWholeCellAndOneShannonMoreDoesNot() {
        val cells = listOf(cell(1, 125_00000000L))
        val x = builder.maxAmountKeepingChange(cells, to)
        val kept = plan(x, cells)
        assertTrue(kept.changeShannons >= min, "change ${kept.changeShannons}")
        val over = plan(x + 1, cells)
        assertTrue(over.changeShannons in 1 until min, "change ${over.changeShannons}")
    }

    @Test fun theDeviceCaseSeventyOfOneHundredTwentyFiveIsDustAndTheAnswerIsBelowIt() {
        val cells = listOf(cell(1, 125_00000000L))
        assertTrue(plan(70_00000000L, cells).changeShannons in 1 until min)
        val x = builder.maxAmountKeepingChange(cells, to)
        assertTrue(x < 70_00000000L && x > 60_00000000L, "x=$x")
    }

    @Test fun changeOfExactlyTheMinimumIsKept() {
        val cells = listOf(cell(1, 125_00000000L))
        val x = builder.maxAmountKeepingChange(cells, to)
        val fee = plan(x, cells).feeShannons
        assertEquals(min, 125_00000000L - x - fee)
    }

    @Test fun aWalletTooSmallToKeepChangeAnswersZero() {
        assertEquals(0L, builder.maxAmountKeepingChange(listOf(cell(1, 100_00000000L)), to))
    }

    @Test fun noCellsAnswerZero() {
        assertEquals(0L, builder.maxAmountKeepingChange(emptyList(), to))
    }

    // Change that is dust against the real fee takes another input when one is unused.
    @Test fun anAmountThatLeavesDustOnTheFirstCellTakesASecondInputInstead() {
        val cells = listOf(cell(1, 100_00000000L), cell(2, 1000_00000000L))
        val plan = plan(9_999_900_000L, cells)
        assertEquals(2, plan.selectedCells.size)
        assertTrue(plan.changeShannons >= min, "change ${plan.changeShannons}")
    }

    // The reselect loop is bounded: hitting the bound refuses the plan instead of emitting dust change.
    @Test fun reselectionBoundRefusesInsteadOfPlanningDustChange() {
        val cells = listOf(cell(1, 100_00000000L), cell(2, 1000_00000000L))
        val recipients = listOf(RecipientOutput(to, 9_999_900_000L))
        val error = kotlin.test.assertFailsWith<IllegalStateException> { builder.planTransfer(recipients, cells, 1) }
        assertTrue(error.message.orEmpty().startsWith("Insufficient balance"), error.message)
        val planned = builder.planTransfer(recipients, cells, cells.size + 1)
        assertTrue(planned.changeShannons >= min)
    }

    // Many mixed cells and amounts near the dust edge always terminate: a plan or a refusal, never a hang.
    @Test fun manyReselectionCandidatesTerminate() {
        val cells = (1..40).map { cell(it, (61L + it * 3) * 100_000_000L + it * 12_345L) }
        var terminated = 0
        for (n in 1..60) {
            val amount = (61L + n * 17) * 100_000_000L - n * 777L
            runCatching { plan(amount, cells) }
            terminated++
        }
        assertEquals(60, terminated)
    }

    @Test fun theNamedLimitIsNeverAtOrAboveAnAmountThatWasRefused() {
        val cells = listOf(cell(1, 125_00000000L))
        val x = builder.maxAmountKeepingChange(cells, to)
        assertTrue(x < 70_00000000L)
    }
}
