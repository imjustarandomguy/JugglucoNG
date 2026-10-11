package tk.glucodata

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * While phone and watch both read a G7, the phone left out its push of every
 * reading. A watch that held the sensor without reading it (its bond lost,
 * 2026-10-11) then got each value only from its loss alarm, 320 s late. The
 * phone now leaves a push out only for a reading the watch said it read itself
 * ([DirectReadingStatus.phonePushesWhileBothRead]).
 *
 * Source checks, like WearStartupSyncTests: the push runs on the sync executor
 * against Room and the Data Layer.
 */
class WearSyncAlongsidePushTests {
    private fun source(relative: String): String =
        File(repoRoot(), relative).readText().replace("\r\n", "\n")

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "Common/src/main/cpp/g.cpp").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("repo root not found")
    }

    private val sync get() = source("Common/src/main/java/tk/glucodata/WearSync2.kt")

    private fun after(source: String, anchor: String): String {
        assertTrue("anchor not found: $anchor", source.contains(anchor))
        return source.substringAfter(anchor)
    }

    private fun body(source: String, signature: String): String =
        after(source, signature).substringBefore("\n    }\n")

    @Test
    fun whileBothReadOnlyTheWatchLeavesItsRoutinePushOut() {
        val serve = body(sync, "private fun serveSince(")
        assertTrue(serve, serve.contains("val bothRead = liveTail && SensorOwnershipRuntime.bothRead(serial)"))
        assertTrue(serve, serve.contains("if (bothRead && Applic.isWearable) return@forEach"))
        assertTrue(serve, serve.contains("unlessWatchReadIt = bothRead && !pushCarriesMore(serial)"))
        assertFalse(serve, serve.contains("if (liveTail && SensorOwnershipRuntime.bothRead(serial)"))
    }

    @Test
    fun aPushThatCarriesMoreThanTheReadingIsNeverLeftOut() {
        // The values frozen for display, a change of them on its way, and, by time, the
        // flag that starts history repair on a watch that has heard none for a while.
        val more = after(sync, "private fun pushCarriesMore(serial: String): Boolean =").substringBefore("\n\n")
        assertTrue(more, more.contains("CalibrationAccess.shouldFreezeDisplayedValues() ||"))
        assertTrue(more, more.contains("pendingSealSyncFromSec.get() != Long.MAX_VALUE ||"))
        assertTrue(more, more.contains(">= BOTH_READ_PUSH_INTERVAL_MS"))
        val serve = body(sync, "private fun serveSensorSince(")
        assertTrue(serve, serve.contains("servedToWatchMs[serial.lowercase()] = System.currentTimeMillis()"))
    }

    @Test
    fun thePhoneLeavesItOutOnlyForTheNewestReadingTheWatchReadItself() {
        val serve = body(sync, "private fun serveSensorSince(")
        val decide = after(serve, "if (unlessWatchReadIt) {")
        assertTrue(decide, decide.contains("val newestMs = points.lastOrNull()?.timestamp ?: 0L"))
        assertTrue(decide, decide.contains("val watch = SensorOwnershipRuntime.peerDirectReading(serial)"))
        assertTrue(decide, decide.contains("DirectReadingStatus.phonePushesWhileBothRead(watch, newestMs)"))
        // Decided before anything goes out: the calibration travels with a push only.
        val leftOut = serve.indexOf("if (!push) return true")
        assertTrue(serve, leftOut >= 0 && leftOut < serve.indexOf("sendCalibration(serial)"))
    }

    @Test
    fun theWatchsWordIsItsOwnNewestReadingNotThatItHoldsTheSensor() {
        val runtime = source("Common/src/main/java/tk/glucodata/SensorOwnershipRuntime.kt")
        val peer = body(runtime, "fun peerDirectReading(serial: String?): DirectReadingFact")
        assertTrue(peer, peer.contains("peerReportFor(target)?.directReading ?: DirectReadingFact.UNKNOWN"))
        assertFalse(peer, peer.contains("owns"))
    }

    @Test
    fun aReadingTheDriverHandsOnIsStillPushed() {
        val gatt = source("Common/src/main/java/tk/glucodata/SuperGattCallback.java")
        assertTrue(gatt.contains("if (pushToPeer)\n            WearSync2.pushTail(SerialNumber, timmsec);"))
        assertTrue(body(sync, "fun pushTail(").contains("serveSince(tailStartSec(), liveTail = true)"))
    }

    @Test
    fun thePushCarriesTheReadingItFollows() {
        val gatt = source("Common/src/main/java/tk/glucodata/SuperGattCallback.java")
        val accepted = after(gatt, "markLocalReadingAccepted(timmsec);\n            // The push that follows")
            .substringBefore("dowithglucose(")
        assertTrue(
            accepted,
            accepted.contains("WearSync2.noteLocalReading(SerialNumber, nativeReadingTimeMs(SerialNumber, timmsec), autoMgdl, rawMgdl);"),
        )
        val serve = body(sync, "private fun serveSensorSince(")
        // Merged before the newest is taken, so "the watch read it" is decided on this reading.
        val merged = serve.indexOf("else WearPushGate.withReading(stored, takenReading(serial), fromSec * 1000L)")
        assertTrue(serve, merged >= 0 && merged < serve.indexOf("val newestMs = points.lastOrNull()?.timestamp ?: 0L"))
        // The gate decides before anything is queued: no more dropped pushes for newer readings.
        val push = body(sync, "fun pushTail(").substringBefore("executor.execute")
        assertTrue(push, push.contains("pushGate.shouldPush(sensorKey(serial).orEmpty(), readingMs, now)"))
        assertFalse(push, push.contains("compareAndSet"))
    }
}
