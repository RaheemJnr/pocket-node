package com.rjnr.pocketnode.data.transaction

import com.rjnr.pocketnode.data.gateway.models.DaoConstants
import com.rjnr.pocketnode.data.gateway.models.*
import com.rjnr.pocketnode.data.validation.NetworkValidator
import org.junit.Assert.*
import org.junit.Test

class TransactionBuilderDaoTest {

    private val builder = TransactionBuilder(NetworkValidator())
    private val testPrivateKey = ByteArray(32) { (it + 1).toByte() }
    private val testScript = Script(
        codeHash = Script.SECP256K1_CODE_HASH,
        hashType = "type",
        args = "0x" + "aa".repeat(20)
    )

    private fun makeCell(capacityShannons: Long, index: Int = 0): Cell = Cell(
        outPoint = OutPoint("0x" + "ab".repeat(32), "0x${index.toString(16)}"),
        capacity = "0x${capacityShannons.toString(16)}",
        blockNumber = "0x100",
        lock = testScript,
        data = "0x"
    )

    private fun makeDepositCell(): Cell = Cell(
        outPoint = OutPoint("0x" + "cd".repeat(32), "0x0"),
        capacity = "0x${DaoConstants.MIN_DEPOSIT_SHANNONS.toString(16)}",
        blockNumber = "0x100",
        lock = testScript,
        type = DaoConstants.DAO_TYPE_SCRIPT,
        data = "0x0000000000000000"
    )

    private fun makeWithdrawingCell(): Cell = Cell(
        outPoint = OutPoint("0x" + "cc".repeat(32), "0x0"),
        capacity = "0x${DaoConstants.MIN_DEPOSIT_SHANNONS.toString(16)}",
        blockNumber = "0x200",
        lock = testScript,
        type = DaoConstants.DAO_TYPE_SCRIPT
    )

    @Test fun `DAO funding preserves application data while explicit typed deposit remains spendable`() {
        val safe = makeCell(300_00000000L, 1)
        val protected = listOf(
            makeCell(120_00000000L, 2).copy(data = "0x01"),
            makeCell(120_00000000L, 3).copy(data = "0x00"),
            makeCell(120_00000000L, 4).copy(data = ""),
            makeCell(120_00000000L, 5).copy(type = DaoConstants.DAO_TYPE_SCRIPT),
            makeCell(120_00000000L, 6).copy(lock = testScript.copy(args = "0x" + "bb".repeat(20))),
        )
        val deposit = builder.buildDaoDeposit(DaoConstants.MIN_DEPOSIT_SHANNONS, protected + safe,
            testScript, testPrivateKey, NetworkType.TESTNET)
        assertEquals(listOf(safe.outPoint), deposit.cellInputs.map { it.previousOutput })
        assertEquals("0x0000000000000000", deposit.outputsData.first())
        val daoCell = makeDepositCell()
        val withdraw = builder.buildDaoWithdraw(daoCell, 256, "0x" + "ee".repeat(32), testScript,
            testPrivateKey, NetworkType.TESTNET, protected + safe)
        assertEquals(listOf(daoCell.outPoint, safe.outPoint), withdraw.cellInputs.map { it.previousOutput })
        assertEquals(DaoConstants.DAO_TYPE_SCRIPT, withdraw.cellOutputs.first().type)
        assertEquals("0x0001000000000000", withdraw.outputsData.first())
    }

    // --- buildDaoDeposit ---

    @Test
    fun `buildDaoDeposit output has DAO type script`() {
        val tx = builder.buildDaoDeposit(
            amountShannons = DaoConstants.MIN_DEPOSIT_SHANNONS,
            availableCells = listOf(makeCell(20_000_00000000L)),
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET
        )
        assertEquals(DaoConstants.DAO_TYPE_SCRIPT, tx.cellOutputs[0].type)
    }

    @Test
    fun `buildDaoDeposit first output data is 8 zero bytes`() {
        val tx = builder.buildDaoDeposit(
            amountShannons = DaoConstants.MIN_DEPOSIT_SHANNONS,
            availableCells = listOf(makeCell(20_000_00000000L)),
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET
        )
        assertEquals("0x0000000000000000", tx.outputsData[0])
    }

    @Test
    fun `buildDaoDeposit has secp256k1 and DAO cell deps`() {
        val tx = builder.buildDaoDeposit(
            amountShannons = DaoConstants.MIN_DEPOSIT_SHANNONS,
            availableCells = listOf(makeCell(20_000_00000000L)),
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET
        )
        assertEquals(2, tx.cellDeps.size)
        assertEquals(CellDep.SECP256K1_TESTNET, tx.cellDeps[0])
        assertEquals(DaoConstants.daoCellDep(NetworkType.TESTNET), tx.cellDeps[1])
    }

    @Test
    fun `buildDaoDeposit creates change output when sufficient`() {
        val tx = builder.buildDaoDeposit(
            amountShannons = DaoConstants.MIN_DEPOSIT_SHANNONS,
            availableCells = listOf(makeCell(20_000_00000000L)),
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET
        )
        assertEquals(2, tx.cellOutputs.size)
        assertNull(tx.cellOutputs[1].type)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `buildDaoDeposit rejects below minimum deposit`() {
        builder.buildDaoDeposit(
            amountShannons = DaoConstants.MIN_DEPOSIT_SHANNONS - 1,
            availableCells = listOf(makeCell(20_000_00000000L)),
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET
        )
    }

    @Test
    fun `buildDaoDeposit throws on insufficient balance`() {
        try {
            builder.buildDaoDeposit(
                amountShannons = DaoConstants.MIN_DEPOSIT_SHANNONS,
                availableCells = listOf(makeCell(100_00000000L)), // 100 CKB < 102 needed
                senderScript = testScript,
                privateKey = testPrivateKey,
                network = NetworkType.TESTNET
            )
            fail("Should throw on insufficient balance")
        } catch (e: Exception) {
            assertTrue(e.message!!.contains("Insufficient"))
        }
    }

    // --- planDaoDeposit: the prompt-free dry run ---

    @Test
    fun `planDaoDeposit refuses dust change, like the build`() {
        // One spendable 500 CKB cell (the other is reserved by an in-flight
        // send, say), 450 CKB deposit: about 50 CKB of change, below 61.
        val cells = listOf(makeCell(500_00000000L))
        val planError = runCatching { builder.planDaoDeposit(450_00000000L, cells) }.exceptionOrNull()
        val buildError = runCatching {
            builder.buildDaoDeposit(450_00000000L, cells, testScript, testPrivateKey, NetworkType.TESTNET)
        }.exceptionOrNull()
        assertTrue(planError is IllegalStateException)
        assertTrue(planError!!.message!!.startsWith("Dust change refused"))
        assertEquals(planError.message, buildError?.message)
    }

    /**
     * The refusal text carries the change in machine format; the classifier reads it back as
     * exact shannons so the screen can show it in the user's locale.
     */
    @Test
    fun `planDaoDeposit dust refusal classifies with the exact change`() {
        val cells = listOf(makeCell(500_00000000L))
        val error = runCatching { builder.planDaoDeposit(450_00000000L, cells) }.exceptionOrNull()!!
        val fee = builder.estimateTransferFee(1, 2)
        val classified = com.rjnr.pocketnode.data.send.classifySendError(error.message)
        assertEquals(com.rjnr.pocketnode.data.send.SendErrorKey.DUST_CHANGE, classified.key)
        assertEquals(500_00000000L - 450_00000000L - fee, classified.amountShannons)
        assertEquals(null, classified.shownDetail)
    }

    @Test
    fun `planDaoDeposit takes a second cell to escape the dust zone, matching the build`() {
        // Two 500 CKB cells, 450 CKB: smallest-first selection keeps going past
        // the first cell because 50 CKB change would be dust.
        val cells = listOf(makeCell(500_00000000L, 0), makeCell(500_00000000L, 1))
        val plan = builder.planDaoDeposit(450_00000000L, cells)
        val tx = builder.buildDaoDeposit(450_00000000L, cells, testScript, testPrivateKey, NetworkType.TESTNET)
        assertEquals(2, plan.selectedCells.size)
        assertEquals(plan.selectedCells.size, tx.cellInputs.size)
        assertTrue(plan.changeShannons >= TransactionBuilder.MIN_CELL_CAPACITY)
        assertEquals("0x${plan.changeShannons.toString(16)}", tx.cellOutputs[1].capacity)
    }

    @Test
    fun `planDaoDeposit refuses an amount the cells cannot cover`() {
        val error = runCatching {
            builder.planDaoDeposit(600_00000000L, listOf(makeCell(500_00000000L)))
        }.exceptionOrNull()
        assertTrue(error!!.message!!.startsWith("Insufficient balance"))
        // The figures are bare shannon integers in the refusal; the classifier reads
        // them back so each platform can show them through its own locale formatter.
        // Note "need" is the amount plus the selection reservation (DEFAULT_FEE), not
        // the fee the deposit would pay.
        val classified = com.rjnr.pocketnode.data.send.classifySendError(error.message)
        assertEquals(500_00000000L, classified.haveShannons)
        assertEquals(600_00000000L + TransactionBuilder.DEFAULT_FEE, classified.needShannons)
    }

    @Test
    fun `buildDaoDeposit uses mainnet cell deps for MAINNET`() {
        val tx = builder.buildDaoDeposit(
            amountShannons = DaoConstants.MIN_DEPOSIT_SHANNONS,
            availableCells = listOf(makeCell(20_000_00000000L)),
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.MAINNET
        )
        assertEquals(CellDep.SECP256K1_MAINNET, tx.cellDeps[0])
        assertEquals(DaoConstants.daoCellDep(NetworkType.MAINNET), tx.cellDeps[1])
    }

    // --- buildDaoWithdraw ---

    @Test
    fun `buildDaoWithdraw data contains block number in little-endian`() {
        val tx = builder.buildDaoWithdraw(
            depositCell = makeDepositCell(),
            depositBlockNumber = 12345L,
            depositBlockHash = "0x" + "ee".repeat(32),
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET,
            availableCells = listOf(makeCell(200_00000000L, index = 1))
        )
        // 12345 = 0x3039, LE bytes: 39 30 00 00 00 00 00 00
        assertEquals("0x3930000000000000", tx.outputsData[0])
    }

    @Test
    fun `buildDaoWithdraw has deposit block hash in header deps`() {
        val depositBlockHash = "0x" + "ee".repeat(32)
        val tx = builder.buildDaoWithdraw(
            depositCell = makeDepositCell(),
            depositBlockNumber = 100L,
            depositBlockHash = depositBlockHash,
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET,
            availableCells = listOf(makeCell(200_00000000L, index = 1))
        )
        assertEquals(1, tx.headerDeps.size)
        assertEquals(depositBlockHash, tx.headerDeps[0])
    }

    @Test
    fun `buildDaoWithdraw output has DAO type script`() {
        val tx = builder.buildDaoWithdraw(
            depositCell = makeDepositCell(),
            depositBlockNumber = 100L,
            depositBlockHash = "0x" + "ee".repeat(32),
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET,
            availableCells = listOf(makeCell(200_00000000L, index = 1))
        )
        assertEquals(DaoConstants.DAO_TYPE_SCRIPT, tx.cellOutputs[0].type)
    }

    @Test
    fun `buildDaoWithdraw includes fee input cell so fee is positive (#119)`() {
        val feeCellCapacity = 200_00000000L
        val tx = builder.buildDaoWithdraw(
            depositCell = makeDepositCell(),
            depositBlockNumber = 100L,
            depositBlockHash = "0x" + "ee".repeat(32),
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET,
            availableCells = listOf(makeCell(feeCellCapacity, index = 1))
        )
        // 1 deposit input + 1 fee input
        assertEquals(2, tx.cellInputs.size)
        // First output is the withdrawing cell — same capacity as the deposit
        val depositCapacity = DaoConstants.MIN_DEPOSIT_SHANNONS
        assertEquals("0x${depositCapacity.toString(16)}", tx.cellOutputs[0].capacity)
        // Total inputs > total outputs so fee > 0 (the heart of the #119 fix)
        val totalInputs = depositCapacity + feeCellCapacity
        val totalOutputs = tx.cellOutputs.sumOf { it.capacity.removePrefix("0x").toLong(16) }
        assertEquals(true, totalInputs > totalOutputs)
    }

    @Test
    fun `buildDaoWithdraw throws when no fee-covering cells available`() {
        try {
            builder.buildDaoWithdraw(
                depositCell = makeDepositCell(),
                depositBlockNumber = 100L,
                depositBlockHash = "0x" + "ee".repeat(32),
                senderScript = testScript,
                privateKey = testPrivateKey,
                network = NetworkType.TESTNET,
                availableCells = emptyList()
            )
            org.junit.Assert.fail("Expected exception")
        } catch (e: Exception) {
            org.junit.Assert.assertTrue(
                "expected 'Insufficient' in '${e.message}'",
                e.message?.contains("Insufficient") == true
            )
            // Classified as a fee shortfall, not "this transaction needs": the
            // figures are the fee and what the plain cells hold (none here).
            val classified = com.rjnr.pocketnode.data.send.classifySendError(e.message)
            assertEquals(com.rjnr.pocketnode.data.send.SendErrorKey.FEE_SHORTFALL, classified.key)
            assertEquals(0L, classified.haveShannons)
            assertTrue(classified.needShannons!! >= TransactionBuilder.MIN_FEE)
        }
    }

    /**
     * #490: a phase-1 withdraw paid 100,000 shannons (the flat DEFAULT_FEE
     * reservation) where a plain send and a DAO deposit of the same shape paid
     * 1,000. The withdraw is now priced by the same size-based estimator, so
     * its fee must sit in the same band as a comparable deposit rather than
     * two orders of magnitude above it.
     */
    @Test
    fun `buildDaoWithdraw fee is in the same band as a deposit of similar size`() {
        val depositInputs = listOf(makeCell(20_000_00000000L, index = 3))
        val depositTx = builder.buildDaoDeposit(
            amountShannons = DaoConstants.MIN_DEPOSIT_SHANNONS,
            availableCells = depositInputs,
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET
        )
        val depositFee = paidFee(depositTx, depositInputs)

        val feeCell = makeCell(200_00000000L, index = 1)
        val depositCell = makeDepositCell()
        val withdrawTx = builder.buildDaoWithdraw(
            depositCell = depositCell,
            depositBlockNumber = 100L,
            depositBlockHash = "0x" + "ee".repeat(32),
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET,
            availableCells = listOf(feeCell)
        )
        val withdrawFee = paidFee(withdrawTx, listOf(depositCell, feeCell))

        assertTrue("withdraw fee $withdrawFee below the floor", withdrawFee >= TransactionBuilder.MIN_FEE)
        assertTrue(
            "withdraw fee $withdrawFee must not be the flat reservation",
            withdrawFee < TransactionBuilder.DEFAULT_FEE
        )
        assertTrue(
            "withdraw fee $withdrawFee out of band vs deposit fee $depositFee",
            withdrawFee <= depositFee * 2 && withdrawFee * 2 >= depositFee
        )

        // The band alone would pass if both were wrong in the same direction.
        // At the standard 1000 shannons/KB relay rate a transaction must pay
        // at least one shannon per serialized byte, so measure the real
        // molecule size and require the fee to cover it. This is the
        // assertion that fails if a future estimator undershoots a DAO shape
        // the way the transfer formula undershot fragmented sends (#395).
        assertFeeCoversSerializedSize(withdrawTx, withdrawFee)
        assertFeeCoversSerializedSize(depositTx, depositFee)
    }

    @Test
    fun `buildDaoUnlock fee covers the serialized transaction`() {
        val maxWithdraw = 10_300_000_000L
        val tx = builder.buildDaoUnlock(
            withdrawingCell = makeWithdrawingCell(),
            maxWithdraw = maxWithdraw,
            sinceValue = "0x2000180000b0000a",
            depositBlockHash = "0x" + "aa".repeat(32),
            withdrawBlockHash = "0x" + "bb".repeat(32),
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET
        )
        // The unlock pays out of the withdrawing cell's own capacity, so the
        // fee is what the output gives up.
        val fee = maxWithdraw - tx.cellOutputs[0].capacity.removePrefix("0x").toLong(16)
        assertTrue("unlock fee $fee below the floor", fee >= TransactionBuilder.MIN_FEE)
        assertFeeCoversSerializedSize(tx, fee)
    }

    /** At 1000 shannons/KB a transaction must pay at least one shannon per serialized byte. */
    private fun assertFeeCoversSerializedSize(tx: Transaction, fee: Long) {
        val size = builder.serializedSizeWithWitnesses(tx)
        assertTrue(
            "fee $fee does not cover $size serialized bytes at the minimum relay rate",
            fee >= size
        )
    }

    /** Fee actually paid: inputs consumed minus capacity returned to outputs. */
    private fun paidFee(tx: Transaction, inputCells: List<Cell>): Long {
        val totalIn = tx.cellInputs.sumOf { input ->
            val cell = inputCells.first { it.outPoint == input.previousOutput }
            cell.capacity.removePrefix("0x").toLong(16)
        }
        val totalOut = tx.cellOutputs.sumOf { it.capacity.removePrefix("0x").toLong(16) }
        return totalIn - totalOut
    }

    // --- buildDaoUnlock ---

    @Test
    fun `buildDaoUnlock header deps order is deposit then withdraw`() {
        val depositHash = "0x" + "aa".repeat(32)
        val withdrawHash = "0x" + "bb".repeat(32)
        val tx = builder.buildDaoUnlock(
            withdrawingCell = makeWithdrawingCell(),
            maxWithdraw = 10_300_000_000L,
            sinceValue = "0x2000180000b0000a",
            depositBlockHash = depositHash,
            withdrawBlockHash = withdrawHash,
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET
        )
        assertEquals(2, tx.headerDeps.size)
        assertEquals(depositHash, tx.headerDeps[0])
        assertEquals(withdrawHash, tx.headerDeps[1])
    }

    @Test
    fun `buildDaoUnlock witness carries deposit header index in input_type not output_type (#315)`() {
        val tx = builder.buildDaoUnlock(
            withdrawingCell = makeWithdrawingCell(),
            maxWithdraw = 10_300_000_000L,
            sinceValue = "0x2000180000b0000a",
            depositBlockHash = "0x" + "aa".repeat(32),
            withdrawBlockHash = "0x" + "bb".repeat(32),
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET
        )

        // Parse the molecule WitnessArgs table: [totalSize u32le][off0][off1][off2]
        // followed by lock / input_type / output_type BytesOpt fields.
        val witness = tx.witnesses[0].removePrefix("0x")
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        fun u32le(offset: Int): Int =
            (witness[offset].toInt() and 0xff) or
                ((witness[offset + 1].toInt() and 0xff) shl 8) or
                ((witness[offset + 2].toInt() and 0xff) shl 16) or
                ((witness[offset + 3].toInt() and 0xff) shl 24)

        val totalSize = u32le(0)
        val lockOffset = u32le(4)
        val inputTypeOffset = u32le(8)
        val outputTypeOffset = u32le(12)
        assertEquals(witness.size, totalSize)

        // lock = 65-byte signature wrapped in fixvec (4-byte length prefix)
        assertEquals(65 + 4, inputTypeOffset - lockOffset)

        // input_type = Some(8-byte LE deposit header index 0): fixvec len 8 + 8 zero bytes.
        // dao.c reads the header index from input_type (MolReader_WitnessArgs_get_input_type);
        // a None input_type fails on-chain script verification.
        val inputTypeField = witness.copyOfRange(inputTypeOffset, outputTypeOffset)
        assertEquals(12, inputTypeField.size)
        assertEquals(8, (inputTypeField[0].toInt() and 0xff))
        assertTrue(inputTypeField.copyOfRange(4, 12).all { it == 0.toByte() })

        // output_type = None (zero-length field)
        assertEquals(totalSize, outputTypeOffset)
    }

    @Test
    fun `buildDaoUnlock output has no type script`() {
        val tx = builder.buildDaoUnlock(
            withdrawingCell = makeWithdrawingCell(),
            maxWithdraw = 10_300_000_000L,
            sinceValue = "0x2000180000b0000a",
            depositBlockHash = "0x" + "aa".repeat(32),
            withdrawBlockHash = "0x" + "bb".repeat(32),
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET
        )
        assertNull(tx.cellOutputs[0].type)
    }

    @Test
    fun `buildDaoUnlock output capacity is maxWithdraw minus fee`() {
        val maxWithdraw = 10_300_000_000L
        val tx = builder.buildDaoUnlock(
            withdrawingCell = makeWithdrawingCell(),
            maxWithdraw = maxWithdraw,
            sinceValue = "0x2000180000b0000a",
            depositBlockHash = "0x" + "aa".repeat(32),
            withdrawBlockHash = "0x" + "bb".repeat(32),
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET
        )
        // #490: the fee is the dynamic estimate for the 1-in/1-out unlock, not
        // the flat DEFAULT_FEE reservation.
        val expected = maxWithdraw - builder.estimateTransferFee(inputCount = 1, outputCount = 1)
        val actual = tx.cellOutputs[0].capacity.removePrefix("0x").toLong(16)
        assertEquals(expected, actual)
        assertTrue(
            "unlock must not pay the flat reservation",
            maxWithdraw - actual < TransactionBuilder.DEFAULT_FEE
        )
    }

    @Test
    fun `buildDaoUnlock input has since value set`() {
        val sinceValue = "0x2000180000b0000a"
        val tx = builder.buildDaoUnlock(
            withdrawingCell = makeWithdrawingCell(),
            maxWithdraw = 10_300_000_000L,
            sinceValue = sinceValue,
            depositBlockHash = "0x" + "aa".repeat(32),
            withdrawBlockHash = "0x" + "bb".repeat(32),
            senderScript = testScript,
            privateKey = testPrivateKey,
            network = NetworkType.TESTNET
        )
        assertEquals(sinceValue, tx.cellInputs[0].since)
    }
}
