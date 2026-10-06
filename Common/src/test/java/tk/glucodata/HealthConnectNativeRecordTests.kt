package tk.glucodata

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Health Connect finds a driver's native record through nativeSensorPtr(), and
 * the export cursor survives a direct-stream window rebase.
 *
 * iCan writes its native record by name and keeps no dataptr, so the base
 * getsensorptr(dataptr) lookup never found it and no iCan reading reached
 * Health Connect. rebaseDirectStreamWindow zeroed pollcount but left the
 * cursor pointing into the old window, stalling the export and then skipping
 * everything refilled below it. Source checks, like
 * HealthConnectNullSensorptrTests: the natives live in libg.so.
 */
class HealthConnectNativeRecordTests {
    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "Common/src/main/cpp/g.cpp").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("repo root not found")
    }

    private fun flattened(relative: String): String =
        File(repoRoot(), relative).readText().replace(Regex("\\s+"), " ")

    @Test
    fun exportAsksTheCallbackForItsNativeRecord() {
        val callback = flattened("Common/src/main/java/tk/glucodata/SuperGattCallback.java")
        val export = callback.substring(callback.indexOf("protected final void exportToHealthConnect()"))
            .substringBefore("protected void handleGlucoseResult(")
        assertTrue(export.contains("final long sensorptr = nativeSensorPtr();"))
        assertFalse(
            "the export must not bypass nativeSensorPtr(), or drivers without a dataptr drop out again",
            export.contains("getsensorptr(dataptr)"),
        )
        assertTrue(callback.contains("protected long nativeSensorPtr() { return Natives.getsensorptr(dataptr); }"))
    }

    @Test
    fun iCanResolvesItsNativeRecordByName() {
        val ican = flattened("Common/src/main/java/tk/glucodata/drivers/icanhealth/ICanHealthBleManager.kt")
        assertTrue(ican.contains("override fun nativeSensorPtr(): Long = resolveNativeSensorPtr(SerialNumber)"))
    }

    @Test
    fun rebaseCarriesTheHealthConnectCursorIntoTheNewWindow() {
        val hpp = flattened("Common/src/main/cpp/SensorGlucoseData.hpp")
        val rebase = hpp.substring(hpp.indexOf("void rebaseDirectStreamWindow(uint32_t starttime) {"))
            .substringBefore("void sendbluetoothOn(")
        val shift = rebase.indexOf("(static_cast<int64_t>(starttime) - info->starttime) / 60")
        val moved = rebase.indexOf("info->healthconnectiter = static_cast<uint16_t>(")
        val overwrite = rebase.indexOf("info->starttime = starttime;")
        assertTrue("rebase must shift the cursor by the window's move in minutes", shift >= 0 && moved > shift)
        assertTrue("the shift must be measured against the old starttime", overwrite > moved)
        assertTrue(
            "a cursor behind the new window start clamps to 0 (from pollstart), never wraps",
            rebase.contains("std::clamp<int64_t>(moved, 0, UINT16_MAX)"),
        )
        // What is refilled below the cursor was exported from the old window: not late.
        assertTrue(rebase.indexOf("HealthConnectSentSlots::rebased(getsensordir(), info->healthconnectiter);") > moved)
    }

    /** Runs the production bookkeeping against a sensor in memory (requires a host C++ compiler). */
    @Test
    fun aReadingBehindTheCursorIsSentOnceAndNothingElseAgain() {
        val directory = Files.createTempDirectory("healthconnect-sent-test").toFile()
        try {
            val binary = File(directory, "test").path
            val source = File(repoRoot(), "Common/src/test/resources/native/healthconnect_sent_slots.cpp").path
            val headers = File(repoRoot(), "Common/src/main/cpp").path
            run(directory, listOf(System.getenv("CXX") ?: "c++", "-std=c++17", "-I$headers", source, "-o", binary))
            run(directory, listOf(binary, File(directory, "sensors").path))
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun run(directory: File, command: List<String>) {
        val log = File(directory, "output.log")
        val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start()
        val completed = process.waitFor(60, TimeUnit.SECONDS)
        if (!completed) process.destroyForcibly()
        assertTrue("Timed out: $command", completed)
        assertEquals(log.readText(), 0, process.exitValue())
    }
}
