package tk.glucodata

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A device neither scans for nor dials a sensor it must stay off: one the peer
 * owns, or, on a watch, a G7 the phone reads that the watch was not told to read
 * too ([resolveWatchStaysOffAlongside], WatchAlongsideGateTests). The rule is
 * [SensorOwnershipRuntime.blocksLocalConnection]; these source checks keep every
 * way to the radio behind it.
 */
class LocalConnectionGateWiringTests {
    private val root: File = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
        .first { File(it, "Common/src/main/cpp/g.cpp").isFile }

    private fun source(relative: String): String = File(root, relative).readText().replace("\r\n", "\n")

    private fun body(source: String, signature: String, end: String = "\n    }\n"): String {
        assertTrue("not found: $signature", source.contains(signature))
        return source.substringAfter(signature).substringBefore(end)
    }

    private val bluetooth get() = source("Common/src/main/java/tk/glucodata/SensorBluetooth.java")
    private val gatt get() = source("Common/src/main/java/tk/glucodata/SuperGattCallback.java")

    /**
     * The gate is asked under a callback's own monitor, and the roster's lock is
     * taken before that one: a caller passes the callback it has, never a name to
     * look one up by.
     */
    @Test
    fun everyCallerHandsOverTheCallbackItHas() {
        val call = Regex("""SensorOwnershipRuntime\.blocksLocalConnection\(([^)]*)\)""")
        val arguments = listOf("main", "dex", "mobile", "wear").flatMap { set ->
            File(root, "Common/src/$set/java").walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .flatMap { file -> call.findAll(file.readText()).map { it.groupValues[1] } }
                .toList()
        }
        assertTrue("found only ${arguments.size} callers", arguments.size >= 15)
        assertEquals(emptyList<String>(), arguments.filterNot { it in setOf("this", "cb", "one", "match.callback") })
    }

    @Test
    fun aSensorThisDeviceStaysOffIsNoScanTarget() {
        val needs = body(bluetooth, "boolean needsBluetoothDiscovery(SuperGattCallback cb) {")
        assertTrue(needs, needs.contains("if (SensorOwnershipRuntime.blocksLocalConnection(cb)) {\n            return false;"))
        // It starts no scan, keeps none running, retries none and adds no filter.
        assertTrue(body(bluetooth, "boolean hasPendingScanTarget(Iterable<SuperGattCallback> callbacks) {")
            .contains("if (needsBluetoothDiscovery(cb)) {"))
        assertTrue(body(bluetooth, "private synchronized void runScan(long generation) {")
            .contains("if (bluetoothIsEnabled() && hasPendingScanTarget(gattcallbacks)) {"))
        assertTrue(body(bluetooth, "public synchronized void stopScan(boolean retry) {").contains("hasPendingScanTarget(gattcallbacks)"))
        assertTrue(body(bluetooth, "for (var cb : gattcallbacks) {\n                        // A network follower", "getService();")
            .contains("if (!needsBluetoothDiscovery(cb))\n                            continue;"))
        assertTrue(body(bluetooth, "static boolean everyScanTargetFound(Iterable<SuperGattCallback> callbacks) {")
            .contains("&& !SensorOwnershipRuntime.blocksLocalConnection(one)"))
    }

    @Test
    fun whatAnotherSensorsScanFindsOfItIsNotHandedOn() {
        val guard = "if (match.callback != null && !SensorOwnershipRuntime.blocksLocalConnection(match.callback)) {\n"
        val single = body(bluetooth, "public void onScanResult(int callbackType, ScanResult scanResult) {", "\n            }\n")
        assertTrue(single, single.contains(guard + "                    match.callback.onScanResult(scanResult);"))
        val batch = body(bluetooth, "public void onBatchScanResults(List<ScanResult> list) {", "\n            }\n")
        assertTrue(batch, batch.contains(guard + "                        match.callback.onScanResult(result);"))
    }

    @Test
    fun everyWayToADialAsksFirst() {
        fun asks(source: String, signature: String, before: String, gate: String, end: String = "\n    }\n") {
            val body = body(source, signature, end)
            assertTrue(signature, body.contains(gate) && body.contains(before) && body.indexOf(gate) < body.indexOf(before))
        }
        val own = "SensorOwnershipRuntime.blocksLocalConnection(this)"
        asks(gatt, "public synchronized boolean connectDevice(long delayMillis) {", "connectPending", own)
        // The dial can run long after it was queued: it asks again.
        asks(gatt, "markConnectRunnableStarted();\n            try {", "device.connectGatt(", own, "\n        };\n")
        asks(gatt, "private void connectionAttemptExpired(BluetoothGatt attempt) {", "connectDevice(0);", own)
        asks(
            source("Common/src/dex/java/tk/glucodata/DexGattCallback.java"),
            "public synchronized boolean connectDevice(long delayMillis) {",
            "setIdleAlarm(",
            own,
        )
        asks(
            source("Common/src/main/java/tk/glucodata/Libre2GattCallback.java").replace("\t", "    "),
            "public synchronized boolean connectDevice(long delayMillis) {",
            "super.connectDevice(",
            own,
        )
        val given = "SensorOwnershipRuntime.blocksLocalConnection(cb)"
        asks(bluetooth, "boolean checkandconnect(SuperGattCallback cb, long delay) {", "mBluetoothAdapter", given)
        asks(bluetooth, "static public void reconnectall() {", "cb.reconnect(now)", given)
    }
}
