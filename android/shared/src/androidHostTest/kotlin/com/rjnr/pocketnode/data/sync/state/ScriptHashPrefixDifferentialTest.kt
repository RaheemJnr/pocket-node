package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.core.crypto.toHexString
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import org.nervos.ckb.type.Script
import org.nervos.ckb.utils.Numeric

/**
 * The log-line script hash prefix against the Java SDK's script hash. The SDK
 * is a test-only oracle in this source set.
 */
class ScriptHashPrefixDifferentialTest {

    @Test
    fun prefixMatchesTheSdkScriptHash() {
        val random = Random(20261220L)
        val hashTypes = listOf(
            Script.HashType.DATA to "data",
            Script.HashType.TYPE to "type",
            Script.HashType.DATA1 to "data1",
            Script.HashType.DATA2 to "data2",
        )
        repeat(2_000) { i ->
            val codeHash = random.nextBytes(32)
            val args = random.nextBytes(random.nextInt(0, 80))
            val (sdkType, name) = hashTypes[i % hashTypes.size]
            val sdk = Numeric.toHexString(Script(codeHash, args, sdkType).computeHash()).removePrefix("0x").take(8)
            assertEquals(sdk, scriptHashPrefix(codeHash.toHexString(), name, args.toHexString()), "iteration $i")
        }
    }
}
