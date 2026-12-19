package com.rjnr.pocketnode.data.events

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Background code must never be able to move funds or stop the node. This scans the source of the
 * shared background event code (the `data/events` folder, subfolders included, and
 * `data/sync/CatchUp.kt`) and of the Android side of it (the app's `data/events` folder and the
 * `SyncCatchUpWorker`) for the symbols that would let it: anything that signs, builds, sends or
 * reads keys, registers scripts, or shuts the node down. A match fails the build, so adding a
 * dependency of that kind to this code is a deliberate act that has to change this list too.
 *
 * It scans the files, not the compiled classes, so a mention in a comment trips it as well; the
 * code keeps to plainer words. Text matching cannot see everything (a helper in another package, a
 * reflective call), so this is a tripwire for the obvious routes, including function references and
 * scope functions on the node, not a proof.
 *
 * Lives in the JVM host test source set because reading source files needs `java.io`.
 */
class EventsSourceGuardTest {

    @Test
    fun noSendOrSignSymbols() {
        val files = guardedFiles()
        assertTrue(files.size >= 8, "expected the events sources, CatchUp and the Android side, found ${files.map { it.name }}")
        assertEquals(emptyList<String>(), hitsIn(files), "background code must not reach anything that signs, sends or stops the node")
    }

    @Test
    fun theGuardSeesTheDetectorAndCatchUp() {
        val names = guardedFiles().map { it.name }.toSet()
        assertTrue("ChainEventDetector.kt" in names)
        assertTrue("ChainEventStore.kt" in names)
        assertTrue("CatchUp.kt" in names)
    }

    @Test
    fun theGuardSeesTheAndroidEventsCodeAndTheWorker() {
        val names = guardedFiles().map { it.name }.toSet()
        assertTrue("EventNotifier.kt" in names, "$names")
        assertTrue("EventPassRunner.kt" in names, "$names")
        assertTrue("SyncCatchUpWorker.kt" in names, "$names")
    }

    @Test
    fun theGuardCatchesSubfoldersAndReferenceTricks() {
        val dir = java.nio.file.Files.createTempDirectory("events-guard").toFile()
        try {
            val nested = File(dir, "deep/er").apply { mkdirs() }
            File(nested, "Bad.kt").writeText("val f = lightClient::stop\n")
            File(dir, "Alsobad.kt").writeText("fun x() { with(lightClient) { stop() } }\n")
            File(dir, "Fine.kt").writeText("val ok = lightClient.getTipHeader()\n")
            val hits = hitsIn(kotlinFilesUnder(dir))
            assertTrue(hits.any { it.startsWith("Bad.kt") && "::stop" in it }, "a subfolder file is scanned: $hits")
            assertTrue(hits.any { it.startsWith("Alsobad.kt") && "with(lightClient)" in it }, "a scope function on the node is caught: $hits")
            assertTrue(hits.none { it.startsWith("Fine.kt") })
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun kotlinFilesUnder(dir: File): List<File> =
        dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private fun hitsIn(files: List<File>): List<String> {
        val hits = mutableListOf<String>()
        for (file in files) {
            file.readLines().forEachIndexed { i, line ->
                for (symbol in FORBIDDEN) {
                    if (symbol in line) hits += "${file.name}:${i + 1} mentions $symbol"
                }
            }
        }
        return hits
    }

    private fun guardedFiles(): List<File> {
        val main = File(root, "shared/src/commonMain/kotlin/com/rjnr/pocketnode")
        val app = File(root, "app/src/main/java/com/rjnr/pocketnode")
        return kotlinFilesUnder(File(main, "data/events")) + File(main, "data/sync/CatchUp.kt") +
            kotlinFilesUnder(File(app, "data/events")) + File(app, "data/sync/SyncCatchUpWorker.kt")
    }

    /** The `android` directory: walk up from the test's working directory until `shared/src/commonMain` shows up. */
    private val root: File = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .firstOrNull { File(it, "shared/src/commonMain").isDirectory }
        ?: error("cannot find the android project directory from ${System.getProperty("user.dir")}")

    private companion object {
        val FORBIDDEN = listOf(
            "SendService", "SendPipeline", "DaoService", "WalletKeyStore", "AuthService",
            "KeyManager", "TransactionBuilder", "Signer", "signTransaction",
            "sendTransaction", "setScripts", ".stop(", ".start(", "shutdown(", "quiesceForErase",
            // Routes around a plain call that text matching can still see: a bare call inside a scope
            // function on the node, and references to the forbidden functions.
            "stop()", "start()", "::stop", "::start", "::setScripts", "::sendTransaction",
            "with(lightClient)", "lightClient.run", "lightClient.apply", "lightClient.let", "lightClient.also",
        )
    }
}
