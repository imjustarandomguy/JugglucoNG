package tk.glucodata

/**
 * Bridges managed-driver native poll writes to the Nightscout uploader.
 */
object NightscoutUploadWake {
    private const val TAG = "NightscoutWake"

    /**
     * A journal entry was written, changed or deleted.
     *
     * Cheap enough to call per row: the uploader collapses everything raised before its next
     * pass into one, and one pass sends the whole backlog. Silent when treatments are not
     * being sent, so nothing wakes a network thread for a setting that is off.
     *
     * A follower has no uploader thread at all (Follow and Upload are exclusive), so when it
     * sends its entries they go through their own queue instead.
     */
    @JvmStatic
    fun afterJournalChange() {
        if (followerSendsTreatments()) {
            JournalTreatmentUploadAccess.sendAsFollower()
            return
        }
        if (!runCatching { Natives.getpostTreatments() }.getOrDefault(false)) return
        runCatching {
            Natives.waketreatments()
        }.onFailure {
            Log.stack(TAG, "journal wake failed", it)
        }
    }

    /**
     * The journal was switched back on. Passes that ran while it was off sent and imported
     * nothing and cleared their retry, so ask for one now. Unlike [afterJournalChange] this
     * also covers receive-only: it runs once per switch, so it cannot feed the receive loop.
     */
    @JvmStatic
    fun afterJournalEnabled() {
        if (followerSendsTreatments()) {
            JournalTreatmentUploadAccess.sendAsFollower()
            return
        }
        val wanted = runCatching {
            Natives.getpostTreatments() || JournalTreatmentUploadAccess.getReceiveTreatments()
        }.getOrDefault(false)
        if (!wanted) return
        runCatching {
            Natives.waketreatments()
        }.onFailure {
            Log.stack(TAG, "journal enable wake failed", it)
        }
    }

    /**
     * Follow mode with sending on. Not while the native uploader is also on (the legacy
     * screen can leave both set): that one already sends, and two senders would race.
     */
    @JvmStatic
    fun followerSendsTreatments(): Boolean =
        runCatching {
            !Natives.getuseuploader() &&
                tk.glucodata.drivers.nightscout.NightscoutFollowerRegistry.sendsTreatments(Applic.app)
        }.getOrDefault(false)

    /**
     * The app came to the front.
     *
     * Treatments entered on the server are read back only by a treatment pass, and the readings
     * that wake the uploader all day run one only every quarter of an hour: opening the app to
     * look would show nothing new until a pass came by for another reason (leaving the app, a
     * journal change, a network change). This is the treatments' own wake, not a full pass: a
     * full "Send now" pass also ends the backoff after a refusal, and this is no reason to. It
     * asks for a light read, the newest few treatments on a short interval of their own, as the
     * full read's five minutes would hold back a dose entered just after a read, however often
     * the app is opened to look. Does nothing unless the server is set up and treatments are
     * received.
     */
    @JvmStatic
    fun afterAppToFront() {
        if (!runCatching { Natives.getuseuploader() }.getOrDefault(false)) return
        // Receiving is a journal option, hidden while the journal is off.
        if (!JournalEnabled.isOn(Applic.app) || !JournalTreatmentUploadAccess.getReceiveTreatments()) return
        // Before the wake, so the pass it brings finds the request.
        JournalTreatmentUploadAccess.requestLightReceive()
        runCatching {
            Natives.waketreatments()
        }.onFailure {
            Log.stack(TAG, "app-to-front wake failed", it)
        }
    }

    @JvmStatic
    fun afterLiveNativeWrite(source: String, timestampMillis: Long) = wakeGlucose(source, timestampMillis)

    /** Wake once after writing a recovered or corrected batch, even if no live frame follows. */
    fun afterHistoryNativeWrite(source: String, timestampMillis: Long) = wakeGlucose("$source backfill", timestampMillis)

    private fun wakeGlucose(source: String, timestampMillis: Long) {
        if (timestampMillis <= 0L || !Natives.getuseuploader()) return
        runCatching {
            Natives.wakeNightscoutForLiveReading(source, timestampMillis)
        }.onFailure {
            Log.stack(TAG, "wake failed source=$source timestamp=$timestampMillis", it)
        }
    }
}
