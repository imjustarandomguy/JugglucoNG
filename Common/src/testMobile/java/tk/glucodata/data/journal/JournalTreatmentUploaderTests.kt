package tk.glucodata.data.journal

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.data.journal.JournalTreatmentUploader.MAX_DELETE_ATTEMPTS
import tk.glucodata.data.journal.JournalTreatmentUploader.ReceiveRead
import tk.glucodata.data.journal.JournalTreatmentUploader.TombstoneAction
import tk.glucodata.data.journal.JournalTreatmentUploader.TreatmentWrite
import tk.glucodata.data.journal.JournalTreatmentUploader.tombstoneAction

class JournalTreatmentUploaderTests {
    @Test
    fun cloneJournalRowsAreNeverUploadedToNightscout() {
        assertTrue(JournalTreatmentUploader.isExternalMirrorSource(JournalEntrySource.CLONE.storageValue))
        assertTrue(
            JournalTreatmentUploader.isExternalMirrorSource(
                JournalEntrySource.CLONE_LOCAL_ICE.storageValue
            )
        )
        assertTrue(
            JournalTreatmentUploader.isExternalMirrorSource(
                JournalEntrySource.CLONE_TURN.storageValue
            )
        )
    }

    private fun preset(countsTowardIob: Boolean) = JournalInsulinPresetEntity(
        id = 1,
        displayName = "Test insulin",
        onsetMinutes = 30,
        durationMinutes = 720,
        accentColor = 0,
        curveJson = "",
        isBuiltIn = false,
        isArchived = false,
        countsTowardIob = countsTowardIob,
        sortOrder = 0
    )

    @Test
    fun longInsulinCanBeExcludedWithoutSuppressingOtherTreatments() {
        assertFalse(
            JournalTreatmentUploader.shouldUploadTreatment(
                JournalEntryType.INSULIN.storageValue,
                preset(countsTowardIob = false),
                sendLongInsulin = false
            )
        )
        assertTrue(
            JournalTreatmentUploader.shouldUploadTreatment(
                JournalEntryType.INSULIN.storageValue,
                preset(countsTowardIob = true),
                sendLongInsulin = false
            )
        )
        assertTrue(
            JournalTreatmentUploader.shouldUploadTreatment(
                JournalEntryType.CARBS.storageValue,
                null,
                sendLongInsulin = false
            )
        )
    }

    @Test
    fun longInsulinRemainsEnabledByTheUploadPolicyWhenRequested() {
        assertTrue(
            JournalTreatmentUploader.shouldUploadTreatment(
                JournalEntryType.INSULIN.storageValue,
                preset(countsTowardIob = false),
                sendLongInsulin = true
            )
        )
    }

    @Test
    fun recordedBasalProfilesControlTheNightscoutSwitchIndependentlyOfIob() {
        val type = JournalEntryType.INSULIN.storageValue
        val rapid = preset(countsTowardIob = false)
            .copy(curveProfileId = JournalBuiltInCurveProfile.FIASP.storageValue)
        assertTrue(JournalTreatmentUploader.shouldUploadTreatment(type, rapid, sendLongInsulin = false))
        assertFalse(
            JournalTreatmentUploader.shouldUploadTreatment(
                type, rapid, sendLongInsulin = false,
                recordedProfile = JournalBuiltInCurveProfile.DEGLUDEC.storageValue
            )
        )
    }

    // -- how often treatments are read back ----------------------------------

    @Test
    fun theFirstReadGoesAtOnce() {
        val floor = JournalTreatmentUploader.ReceiveFloor(intervalMillis = 5 * 60_000L)
        assertEquals(0L, floor.waitMillis("v1 https://ns.example.com", 1_000_000L))
    }

    @Test
    fun aPassInsideTheIntervalWaitsForItsRemainder() {
        // The receive/wake loop ran a pass about every two seconds, each one re-reading the
        // newest 240 documents; this is what bounds that to one read per interval.
        val floor = JournalTreatmentUploader.ReceiveFloor(intervalMillis = 5 * 60_000L)
        val key = "v1 https://ns.example.com"
        floor.recordRead(key, 1_000_000L)
        assertEquals(5 * 60_000L - 2_000L, floor.waitMillis(key, 1_002_000L))
        assertEquals(0L, floor.waitMillis(key, 1_000_000L + 5 * 60_000L))
    }

    @Test
    fun anotherServerOrApiVersionIsReadAtOnce() {
        val floor = JournalTreatmentUploader.ReceiveFloor(intervalMillis = 5 * 60_000L)
        floor.recordRead("v1 https://ns.example.com", 1_000_000L)
        assertEquals(0L, floor.waitMillis("v3 https://ns.example.com", 1_001_000L))
        assertEquals(0L, floor.waitMillis("v1 https://other.example.com", 1_001_000L))
    }

    @Test
    fun aClockThatWentBackwardsDoesNotHoldReadsOff() {
        val floor = JournalTreatmentUploader.ReceiveFloor(intervalMillis = 5 * 60_000L)
        val key = "v1 https://ns.example.com"
        floor.recordRead(key, 1_000_000L)
        assertEquals(0L, floor.waitMillis(key, 900_000L))
    }

    // -- a new reading asking for a read -------------------------------------

    private val ageMillis = JournalTreatmentUploader.READING_RECEIVE_MIN_AGE_MILLIS

    private fun readingTriggers(
        floor: JournalTreatmentUploader.ReceiveFloor,
        nowMillis: Long,
        key: String = "v1 https://ns.example.com",
        receiveEnabled: Boolean = true
    ) = JournalTreatmentUploader.readingTriggersReceive(receiveEnabled, floor, key, nowMillis)

    @Test
    fun aReadingAsksForNothingWithReceiveTreatmentsOff() {
        val floor = JournalTreatmentUploader.ReceiveFloor(intervalMillis = 5 * 60_000L)
        assertFalse(readingTriggers(floor, 1_000_000L, receiveEnabled = false))
        floor.recordRead("v1 https://ns.example.com", 1_000_000L)
        assertFalse(readingTriggers(floor, 1_000_000L + 3 * ageMillis, receiveEnabled = false))
    }

    @Test
    fun theFirstReadingAsksAtOnce() {
        val floor = JournalTreatmentUploader.ReceiveFloor(intervalMillis = 5 * 60_000L)
        assertTrue(readingTriggers(floor, 1_000_000L))
    }

    @Test
    fun readingsAskOncePerFifteenMinutesNotOncePerReading() {
        // A reading every minute must not read every minute, and neither must a reading past
        // the light read's floor (it only says a read may go).
        val floor = JournalTreatmentUploader.ReceiveFloor(intervalMillis = 30_000L)
        val key = "v1 https://ns.example.com"
        val slack = JournalTreatmentUploader.READING_RECEIVE_SLACK_MILLIS
        floor.recordRead(key, 1_000_000L)
        for (minute in 1..14) {
            assertFalse("minute $minute", readingTriggers(floor, 1_000_000L + minute * 60_000L))
        }
        assertFalse(readingTriggers(floor, 1_000_000L + ageMillis - slack - 1))
        assertTrue(readingTriggers(floor, 1_000_000L + ageMillis - slack))
        assertEquals(0L, floor.waitMillis(key, 1_000_000L + ageMillis - slack))
    }

    @Test
    fun theThirdReadingFiveMinutesApartAsksThoughItsReadLandedSecondsLate() {
        // The read is recorded when its answer comes, a few seconds after its reading; the
        // readings themselves drift by a second or two. Every third reading still asks.
        val floor = JournalTreatmentUploader.ReceiveFloor(intervalMillis = 30_000L)
        val key = "v1 https://ns.example.com"
        val firstReading = 1_000_000L
        floor.recordRead(key, firstReading + 4_000L)
        assertFalse(readingTriggers(floor, firstReading + 5 * 60_000L + 2_000L))
        assertFalse(readingTriggers(floor, firstReading + 10 * 60_000L - 2_000L))
        assertTrue(readingTriggers(floor, firstReading + 15 * 60_000L - 2_000L))
    }

    @Test
    fun aReadStartsTheFifteenMinutesAgain() {
        val floor = JournalTreatmentUploader.ReceiveFloor(intervalMillis = 5 * 60_000L)
        val key = "v1 https://ns.example.com"
        floor.recordRead(key, 1_000_000L)
        assertTrue(readingTriggers(floor, 1_000_000L + ageMillis))
        floor.recordRead(key, 1_000_000L + ageMillis)
        assertFalse(readingTriggers(floor, 1_000_000L + ageMillis + 60_000L))
        assertTrue(readingTriggers(floor, 1_000_000L + 2 * ageMillis))
    }

    @Test
    fun anotherServerOrApiVersionIsAskedForAtOnce() {
        val floor = JournalTreatmentUploader.ReceiveFloor(intervalMillis = 5 * 60_000L)
        floor.recordRead("v1 https://ns.example.com", 1_000_000L)
        assertTrue(readingTriggers(floor, 1_001_000L, key = "v3 https://ns.example.com"))
        assertTrue(readingTriggers(floor, 1_001_000L, key = "v1 https://other.example.com"))
    }

    @Test
    fun aClockThatWentBackwardsDoesNotHoldReadingsOff() {
        val floor = JournalTreatmentUploader.ReceiveFloor(intervalMillis = 5 * 60_000L)
        floor.recordRead("v1 https://ns.example.com", 1_000_000L)
        assertTrue(readingTriggers(floor, 900_000L))
    }

    // -- a light read when the app comes to the front -------------------------

    private val fullInterval = 5 * 60_000L
    private val lightInterval = 30_000L
    private val key = "v1 https://ns.example.com"

    private fun schedule() = JournalTreatmentUploader.ReceiveSchedule(fullInterval, lightInterval)

    private fun planFor(fullWaitMillis: Long, lightWanted: Boolean, lightWaitMillis: Long) =
        JournalTreatmentUploader.receivePlan(fullWaitMillis, lightWanted, lightWaitMillis)

    @Test
    fun aPassWhoseIntervalIsOverReadsInFullWhateverWokeIt() {
        for (lightWanted in listOf(false, true)) {
            for (lightWait in listOf(0L, 10_000L)) {
                val plan = planFor(fullWaitMillis = 0L, lightWanted = lightWanted, lightWaitMillis = lightWait)
                assertEquals(ReceiveRead.FULL, plan.read)
                assertNull(plan.wakeInMillis)
            }
        }
    }

    @Test
    fun withoutTheAppOpenedAPassInsideTheIntervalWaitsForItsEnd() {
        val plan = planFor(fullWaitMillis = 120_000L, lightWanted = false, lightWaitMillis = 0L)
        assertEquals(ReceiveRead.HOLD, plan.read)
        assertEquals(120_000L, plan.wakeInMillis)
    }

    @Test
    fun openingTheAppInsideTheIntervalReadsTheNewestAndStillBooksTheFullRead() {
        // The pass may also be owed a full read (a journal change raised at the same moment).
        val plan = planFor(fullWaitMillis = 120_000L, lightWanted = true, lightWaitMillis = 0L)
        assertEquals(ReceiveRead.LIGHT, plan.read)
        assertEquals(120_000L, plan.wakeInMillis)
    }

    @Test
    fun openingTheAppAgainInsideTheLightFloorWaitsForTheEarlierEnd() {
        val light = planFor(fullWaitMillis = 120_000L, lightWanted = true, lightWaitMillis = 21_000L)
        assertEquals(ReceiveRead.HOLD, light.read)
        assertEquals(21_000L, light.wakeInMillis)
        val full = planFor(fullWaitMillis = 5_000L, lightWanted = true, lightWaitMillis = 21_000L)
        assertEquals(ReceiveRead.HOLD, full.read)
        assertEquals(5_000L, full.wakeInMillis)
    }

    @Test
    fun aDoseEnteredJustAfterABookedReadArrivesWithinHalfAMinuteOfOpeningTheApp() {
        // A dose reaches the server seconds after a full read, and the app is opened 9 s after
        // that read. The full read's floor would hold the dose back for five minutes however
        // often the app is opened; the light read's holds it for the rest of half a minute.
        val schedule = schedule()
        val readAt = 1_000_000L
        schedule.recordRead(ReceiveRead.FULL, key, readAt)
        schedule.requestLight()
        val opened = schedule.plan(key, readAt + 9_000L)
        assertEquals(ReceiveRead.HOLD, opened.read)
        assertEquals(21_000L, opened.wakeInMillis)
        // The request was kept for the pass the booked wake brings.
        val booked = schedule.plan(key, readAt + 30_000L)
        assertEquals(ReceiveRead.LIGHT, booked.read)
        assertEquals(fullInterval - 30_000L, booked.wakeInMillis)
        schedule.recordRead(ReceiveRead.LIGHT, key, readAt + 30_500L)
        // Used up: the next pass waits for the full read, which still comes at its time.
        val later = schedule.plan(key, readAt + 60_000L)
        assertEquals(ReceiveRead.HOLD, later.read)
        assertEquals(fullInterval - 60_000L, later.wakeInMillis)
        assertEquals(ReceiveRead.FULL, schedule.plan(key, readAt + fullInterval).read)
    }

    @Test
    fun openingTheAppOnceTheIntervalIsOverReadsInFull() {
        val schedule = schedule()
        schedule.recordRead(ReceiveRead.FULL, key, 1_000_000L)
        schedule.requestLight()
        assertEquals(ReceiveRead.FULL, schedule.plan(key, 1_000_000L + fullInterval).read)
        schedule.recordRead(ReceiveRead.FULL, key, 1_000_000L + fullInterval)
        // The full read answered the request too.
        assertEquals(ReceiveRead.HOLD, schedule.plan(key, 1_000_000L + fullInterval + lightInterval).read)
    }

    @Test
    fun aFullReadStartsTheLightFloorToo() {
        val schedule = schedule()
        schedule.recordRead(ReceiveRead.FULL, key, 1_000_000L)
        schedule.requestLight()
        val plan = schedule.plan(key, 1_000_000L + 10_000L)
        assertEquals(ReceiveRead.HOLD, plan.read)
        assertEquals(lightInterval - 10_000L, plan.wakeInMillis)
    }

    @Test
    fun aLightReadStartsTheReadingsQuarterHourButNotTheFullInterval() {
        val schedule = schedule()
        schedule.recordRead(ReceiveRead.FULL, key, 1_000_000L)
        val lightAt = 1_000_000L + fullInterval - 1_000L
        schedule.recordRead(ReceiveRead.LIGHT, key, lightAt)
        assertEquals(ReceiveRead.FULL, schedule.plan(key, 1_000_000L + fullInterval).read)
        // Either kind of read holds the newest documents, which is all a reading asks for.
        assertFalse(readingTriggers(schedule.light, 1_000_000L + ageMillis))
        assertTrue(readingTriggers(schedule.light, lightAt + ageMillis))
    }

    // -- the read a reading asks for -----------------------------------------

    @Test
    fun aPassAReadingRaisedReadsLightWhateverTheFullIntervalSays() {
        for (fullWait in listOf(0L, 120_000L)) {
            for (lightWanted in listOf(false, true)) {
                val plan = JournalTreatmentUploader.receivePlan(fullWait, lightWanted, 0L, readingOnly = true)
                assertEquals("fullWait=$fullWait lightWanted=$lightWanted", ReceiveRead.LIGHT, plan.read)
                assertNull("a reading's read books a full one", plan.wakeInMillis)
            }
        }
    }

    @Test
    fun readingsAloneMakeALightReadEveryQuarterHourAndNoFullOne() {
        // A day of readings five minutes apart, nothing else happening. The newest 240
        // documents every quarter of an hour would be close to a hundred full reads.
        val schedule = schedule()
        val start = 1_000_000L
        var reads = 0
        for (n in 0 until 24 * 12) {
            val readingAt = start + n * 5 * 60_000L + (n % 5 - 2) * 1_000L
            if (!readingTriggers(schedule.light, readingAt)) continue
            schedule.requestReadingRead()
            val plan = schedule.plan(key, readingAt + 1_000L)
            assertEquals("reading $n", ReceiveRead.LIGHT, plan.read)
            assertNull("reading $n books a read", plan.wakeInMillis)
            schedule.recordRead(plan.read, key, readingAt + 4_000L)
            schedule.endPass()
            reads++
        }
        assertEquals(24 * 4, reads)
    }

    @Test
    fun aReadingsRequestLastsItsOwnPassOnly() {
        // The pass stopped before its read; the next one, a journal change, reads in full.
        val schedule = schedule()
        schedule.recordRead(ReceiveRead.FULL, key, 1_000_000L)
        schedule.requestReadingRead()
        schedule.endPass()
        assertEquals(ReceiveRead.FULL, schedule.plan(key, 1_000_000L + ageMillis).read)
    }

    @Test
    fun aHeldPassRecordsNoRead() {
        val schedule = schedule()
        schedule.recordRead(ReceiveRead.HOLD, key, 1_000_000L)
        schedule.requestLight()
        assertEquals(ReceiveRead.FULL, schedule.plan(key, 1_000_001L).read)
    }

    @Test
    fun theLightReadAsksForTheNewestTwentyOnEitherApiVersion() {
        val count = JournalTreatmentUploader.LIGHT_FETCH_COUNT
        assertEquals(20, count)
        assertEquals(
            "https://ns.example.com/api/v1/treatments.json?count=20",
            JournalTreatmentUploader.treatmentFetchUrl("https://ns.example.com", useV3 = false, count = count)
        )
        val v3 = JournalTreatmentUploader.treatmentFetchUrl("https://ns.example.com", useV3 = true, count = count)
        assertTrue(v3, v3.contains("limit=20"))
        // Newest first, so the twenty are the newest twenty.
        assertTrue(v3, v3.contains("sort%24desc=date"))
    }

    // -- what a refusal reports --------------------------------------------

    @Test
    fun aRefusedWriteReportsThePermissionTheServerNamed() {
        // The field case: a role that may create and delete treatments but not update them.
        // The sentence is the actionable part; "403" alone sends people to the wrong setting.
        val body = """{"status":403,"message":"Missing permission api:treatments:update"}"""
        assertEquals("Missing permission api:treatments:update", JournalTreatmentUploader.serverMessage(body))
        assertEquals(
            "403: Missing permission api:treatments:update",
            JournalTreatmentUploader.failureText(403, JournalTreatmentUploader.serverMessage(body))
        )
    }

    @Test
    fun aBodyWithoutAMessageStillReportsSomething() {
        assertEquals("Unauthorized", JournalTreatmentUploader.serverMessage("Unauthorized"))
        assertEquals("""{"status":401}""", JournalTreatmentUploader.serverMessage("""{"status":401}"""))
        // No answer at all: the code stands alone rather than trailing an empty colon.
        assertEquals("-1", JournalTreatmentUploader.failureText(-1, ""))
    }

    // -- a re-upload never costs the server data -----------------------------

    @Test
    fun theOldCopyIsOnlyDeletedOnceTheServerHoldsADifferentNewDocument() {
        // v3: the re-upload carries the old identifier and updates that document in place.
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.KEEP,
            JournalTreatmentUploader.oldCopyAction(oldRemoteId = "jng-j-fe", acceptedRemoteId = "jng-j-fe")
        )
        // v1 upsert: the server stored the new document under the old _id.
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.KEEP,
            JournalTreatmentUploader.oldCopyAction(oldRemoteId = "65a1", acceptedRemoteId = "65a1")
        )
        // v1 create: a second document now exists, so the first one is surplus.
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.DELETE,
            JournalTreatmentUploader.oldCopyAction(oldRemoteId = "65a1", acceptedRemoteId = "65b2")
        )
    }

    @Test
    fun acceptedDeleteClearsTheTombstone() {
        assertEquals(TombstoneAction.CLEAR, tombstoneAction(code = 200, attemptsSoFar = 0))
        assertEquals(TombstoneAction.CLEAR, tombstoneAction(code = 204, attemptsSoFar = 3))
    }

    @Test
    fun aDocumentTheServerNoLongerHasCountsAsDeleted() {
        // The old boolean path retried these forever: the delete can never succeed,
        // and there is nothing left on the server to delete either.
        assertEquals(TombstoneAction.CLEAR, tombstoneAction(code = 404, attemptsSoFar = 0))
        assertEquals(TombstoneAction.CLEAR, tombstoneAction(code = 410, attemptsSoFar = 0))
    }

    @Test
    fun aRefusedDeleteIsRetriedUntilTheAttemptCapThenKeptHere() {
        // 403 is the reported case: a role with api:treatments:create but not :delete.
        assertEquals(TombstoneAction.RETRY, tombstoneAction(code = 403, attemptsSoFar = 0))
        assertEquals(
            TombstoneAction.RETRY,
            tombstoneAction(code = 403, attemptsSoFar = MAX_DELETE_ATTEMPTS - 2)
        )
        // No longer sent, but the tombstone stays: the treatment stays deleted here.
        assertEquals(
            TombstoneAction.KEEP_LOCAL,
            tombstoneAction(code = 403, attemptsSoFar = MAX_DELETE_ATTEMPTS - 1)
        )
        assertEquals(
            TombstoneAction.KEEP_LOCAL,
            tombstoneAction(code = 403, attemptsSoFar = MAX_DELETE_ATTEMPTS)
        )
        assertFalse(
            JournalTreatmentUploader.sendsDelete(
                JournalPendingDeleteEntity(entryId = 1L, nsRemoteId = "65a1", deletedAt = 0L, attempts = MAX_DELETE_ATTEMPTS)
            )
        )
    }

    @Test
    fun aServerErrorOnOneDeleteIsCountedForThatDeleteAlone() {
        // A document the server fails on every time does not hold the queue for good; it is
        // retried on its own, and past the cap kept here, never dropped.
        assertEquals(TombstoneAction.RETRY, tombstoneAction(code = 500, attemptsSoFar = 0))
        assertEquals(TombstoneAction.KEEP_LOCAL, tombstoneAction(code = 500, attemptsSoFar = MAX_DELETE_ATTEMPTS - 1))
    }

    @Test
    fun anAnswerThatIsNotNightscoutsNeverUsesUpADeletesAttempts() {
        // A proxy's or a captive portal's page, or a 500 with no body, says nothing about the
        // document: whatever its status, the pass waits and the delete is not counted, so it is
        // never "failed too often" for it.
        fun action(code: Int, body: String, attemptsSoFar: Int) =
            tombstoneAction(code, attemptsSoFar, JournalTreatmentUploader.answeredByNightscout(code, body))
        val html500 = "<html><body><h1>500 Internal Server Error</h1></body></html>"
        val html403 = "<html><head><title>403 Forbidden</title></head><body>nginx</body></html>"
        val json500 = """{"status":500,"message":"MongoServerError: write failed"}"""
        val json403 = """{"status":403,"message":"Missing permission api:treatments:delete"}"""

        for (attemptsSoFar in listOf(0, MAX_DELETE_ATTEMPTS - 1)) {
            assertEquals(TombstoneAction.WAIT, action(500, html500, attemptsSoFar))
            assertEquals(TombstoneAction.WAIT, action(500, "", attemptsSoFar))
            assertEquals(TombstoneAction.WAIT, action(403, html403, attemptsSoFar))
        }
        assertEquals(TombstoneAction.RETRY, action(500, json500, 0))
        assertEquals(TombstoneAction.KEEP_LOCAL, action(500, json500, MAX_DELETE_ATTEMPTS - 1))
        assertEquals(TombstoneAction.RETRY, action(403, json403, 0))
        assertEquals(TombstoneAction.KEEP_LOCAL, action(403, json403, MAX_DELETE_ATTEMPTS - 1))
    }

    @Test
    fun onlyWhatIsAboutTheWholeServerMakesTheQueueWait() {
        val wait = JournalTreatmentUploader.OperationFailure.WAIT
        for (code in listOf(-1, 401, 408, 429, 502, 503, 504)) {
            assertEquals("$code", wait, JournalTreatmentUploader.operationFailure(code, answeredByNightscout = true))
        }
        // Not Nightscout's answer: the status is not Nightscout's either.
        for (code in listOf(400, 403, 422, 500, 501, 507)) {
            assertEquals("$code", wait, JournalTreatmentUploader.operationFailure(code, answeredByNightscout = false))
        }
        assertEquals(
            JournalTreatmentUploader.OperationFailure.RETRY,
            JournalTreatmentUploader.operationFailure(500, answeredByNightscout = true)
        )
        for (code in listOf(400, 403, 422)) {
            assertEquals(
                JournalTreatmentUploader.OperationFailure.REFUSED,
                JournalTreatmentUploader.operationFailure(code, answeredByNightscout = true)
            )
        }
    }

    @Test
    fun aFailedOperationWaitsLongerEachTimeUpToItsCap() {
        val retryDelay = JournalTreatmentUploader::retryDelayMillis
        assertEquals(0L, retryDelay(0))
        assertEquals(60_000L, retryDelay(1))
        assertEquals(120_000L, retryDelay(2))
        assertEquals(240_000L, retryDelay(3))
        assertEquals(6 * 60 * 60_000L, retryDelay(12))
        assertEquals(6 * 60 * 60_000L, retryDelay(MAX_DELETE_ATTEMPTS))
        assertEquals(6 * 60 * 60_000L, retryDelay(Int.MAX_VALUE))
    }

    @Test
    fun aFailedOperationGoesAgainOnceItsWaitIsUp() {
        val last = 1_700_000_000_000L
        val isDue = JournalTreatmentUploader::isRetryDue
        assertTrue("never failed", isDue(0, 0L, last))
        assertFalse(isDue(1, last, last + 59_000L))
        assertTrue(isDue(1, last, last + 60_000L))
        assertFalse(isDue(3, last, last + 200_000L))
        assertTrue("the clock went back", isDue(3, last, last - 1_000L))
    }

    @Test
    fun anEditThatKeepsFailingCountsItsAttemptsUntilItIsEditedAgain() {
        val retries = JournalTreatmentUploader.EditRetries()
        val now = 1_700_000_000_000L
        val updatedAt = now - 60_000L

        assertTrue(retries.isDue(7L, updatedAt, now))
        assertNull(retries.dueAt(7L, updatedAt))
        assertEquals(1, retries.recordFailure(7L, updatedAt, now))
        assertFalse(retries.isDue(7L, updatedAt, now + 1_000L))
        assertEquals(now + 60_000L, retries.dueAt(7L, updatedAt))
        assertEquals(2, retries.recordFailure(7L, updatedAt, now + 60_000L))
        // Another entry is not held for it.
        assertTrue(retries.isDue(8L, updatedAt, now + 1_000L))
        // A further edit is a new one: tried at once, counted afresh.
        assertTrue(retries.isDue(7L, updatedAt + 5_000L, now + 61_000L))
        assertEquals(1, retries.recordFailure(7L, updatedAt + 5_000L, now + 61_000L))
        retries.clear(7L)
        assertTrue(retries.isDue(7L, updatedAt + 5_000L, now + 62_000L))
    }

    @Test
    fun aFirstUploadHasNoOldCopyToDelete() {
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.KEEP,
            JournalTreatmentUploader.oldCopyAction(oldRemoteId = null, acceptedRemoteId = "65b2")
        )
    }

    // -- a refused entry is not knocked on every few seconds ------------------

    @Test
    fun aFailedEntryIsHeldAndTheHoldGrowsWhileItKeepsFailing() {
        val backoff = JournalTreatmentUploader.SendBackoff(firstDelayMillis = 60_000L, maxDelayMillis = 30 * 60_000L)
        val start = 1_000_000L
        assertFalse(backoff.shouldHold(254L, start))
        backoff.recordFailure(254L, start)
        // The trace: three identical attempts in twelve seconds.
        assertTrue(backoff.shouldHold(254L, start + 4_000L))
        assertTrue(backoff.shouldHold(254L, start + 12_000L))
        assertFalse(backoff.shouldHold(254L, start + 60_000L))
        backoff.recordFailure(254L, start + 60_000L)
        assertTrue(backoff.shouldHold(254L, start + 60_000L + 90_000L))
        assertFalse(backoff.shouldHold(254L, start + 60_000L + 120_000L))
    }

    @Test
    fun theHoldIsCappedAndNeverOutlastsItsCap() {
        val backoff = JournalTreatmentUploader.SendBackoff(firstDelayMillis = 60_000L, maxDelayMillis = 5 * 60_000L)
        var now = 0L
        repeat(10) {
            backoff.recordFailure(7L, now)
            now += 5 * 60_000L
            assertFalse(backoff.shouldHold(7L, now))
        }
    }

    @Test
    fun anotherEntryIsNotHeldForTheFailingOne() {
        val backoff = JournalTreatmentUploader.SendBackoff(firstDelayMillis = 60_000L, maxDelayMillis = 30 * 60_000L)
        backoff.recordFailure(254L, 1_000_000L)
        assertFalse(backoff.shouldHold(255L, 1_001_000L))
    }

    @Test
    fun anAcceptedWriteEndsTheHold() {
        val backoff = JournalTreatmentUploader.SendBackoff(firstDelayMillis = 60_000L, maxDelayMillis = 30 * 60_000L)
        backoff.recordFailure(254L, 1_000_000L)
        backoff.reset()
        assertFalse(backoff.shouldHold(254L, 1_001_000L))
    }

    @Test
    fun aClockThatMovedBackwardsDoesNotHoldTheEntryForLonger() {
        val backoff = JournalTreatmentUploader.SendBackoff(firstDelayMillis = 60_000L, maxDelayMillis = 30 * 60_000L)
        backoff.recordFailure(254L, 1_000_000L)
        assertFalse(backoff.shouldHold(254L, 1_000_000L - 5 * 60_000L))
    }

    /**
     * v3 refuses to let a client move a document's date: an entry whose time was corrected
     * cannot be an update, it has to be a new document. The name carries the time so the
     * uploader can tell the two apart without keeping a second copy of what it last sent.
     */
    @Test
    fun aCorrectedTimeIsADifferentDocument() {
        val atFirst = JournalTreatmentUploader.datedIdentifier(423L, 1_700_000_000_000L)
        val moved = JournalTreatmentUploader.datedIdentifier(423L, 1_700_000_600_000L)

        assertTrue(atFirst != moved)
        assertEquals(
            JournalTreatmentUploader.TreatmentWrite.UPDATE,
            JournalTreatmentUploader.treatmentWrite(atFirst, atFirst)
        )
        // The stored copy is the one at the old time, so this write creates.
        assertEquals(
            JournalTreatmentUploader.TreatmentWrite.CREATE,
            JournalTreatmentUploader.treatmentWrite(atFirst, moved)
        )
        // And then the old copy is the one to remove, which is already the rule.
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.DELETE,
            JournalTreatmentUploader.oldCopyAction(atFirst, moved)
        )
    }

    @Test
    fun aBasalNoteReplacesTheLegacyBolusAndSubsequentEditsStayOnTheNote() {
        val bolus = JournalTreatmentUploader.datedIdentifier(423L, 1_700_000_000_000L)
        val note = NightscoutInsulinIdentity.forUpload(bolus, bolus, basalNote = true)
        val restoredBolus = NightscoutInsulinIdentity.forUpload(bolus, note, basalNote = false)
        assertEquals(
            JournalTreatmentUploader.TreatmentWrite.CREATE,
            JournalTreatmentUploader.treatmentWrite(bolus, note)
        )
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.DELETE,
            JournalTreatmentUploader.oldCopyAction(bolus, note)
        )
        assertEquals(
            JournalTreatmentUploader.TreatmentWrite.UPDATE,
            JournalTreatmentUploader.treatmentWrite(
                note, NightscoutInsulinIdentity.forUpload(bolus, note, basalNote = true)
            )
        )
        assertTrue(restoredBolus != bolus)
        val restoredRevision = NightscoutInsulinIdentity.parse(restoredBolus)!!.revision
        val noteRevision = NightscoutInsulinIdentity.parse(note)!!.revision
        assertTrue(restoredRevision > noteRevision)
    }

    @Test
    fun anEntryTheServerDoesNotHoldIsCreated() {
        val identifier = JournalTreatmentUploader.datedIdentifier(7L, 1_700_000_000_000L)

        assertEquals(
            JournalTreatmentUploader.TreatmentWrite.CREATE,
            JournalTreatmentUploader.treatmentWrite(null, identifier)
        )
    }

    @Test
    fun v3DeletesArePermanentSoLegacyTreatmentReadsCannotShowTheStaleCopy() {
        assertEquals(
            "https://ns.example.com/api/v3/treatments/jng-j-1a7-18bcfe56800?permanent=true",
            JournalTreatmentUploader.treatmentDeleteUrl(
                "https://ns.example.com",
                "jng-j-1a7-18bcfe56800",
                useV3 = true
            )
        )
    }

    @Test
    fun v1DeletesKeepTheirExistingEndpoint() {
        assertEquals(
            "https://ns.example.com/api/v1/treatments/65a1",
            JournalTreatmentUploader.treatmentDeleteUrl(
                "https://ns.example.com",
                "65a1",
                useV3 = false
            )
        )
    }

    /** Written before the time was part of the name: created once under the new name. */
    @Test
    fun anEntryStoredUnderTheOlderNameIsCreatedAfresh() {
        val legacy = "jng-j-1a7"
        val identifier = JournalTreatmentUploader.datedIdentifier(423L, 1_700_000_000_000L)

        assertEquals(
            JournalTreatmentUploader.TreatmentWrite.CREATE,
            JournalTreatmentUploader.treatmentWrite(legacy, identifier)
        )
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.DELETE,
            JournalTreatmentUploader.oldCopyAction(legacy, identifier)
        )
    }

    /** The same amount at the same time is a change to what it says, which v3 allows. */
    @Test
    fun anEditedAmountStaysAnUpdate() {
        val identifier = JournalTreatmentUploader.datedIdentifier(423L, 1_700_000_000_000L)

        assertEquals(
            JournalTreatmentUploader.TreatmentWrite.UPDATE,
            JournalTreatmentUploader.treatmentWrite(identifier, identifier)
        )
        assertEquals(
            JournalTreatmentUploader.OldCopyAction.KEEP,
            JournalTreatmentUploader.oldCopyAction(identifier, identifier)
        )
    }

    @Test
    fun v3CreatesUseTheCollectionAndUpdatesUseTheDocumentEndpoint() {
        val baseUrl = "https://ns.example.com"
        val identifier = "jng-j-1a7-18bcfe56800"

        assertEquals(
            "$baseUrl/api/v3/treatments",
            JournalTreatmentUploader.treatmentWriteUrl(
                baseUrl,
                identifier,
                JournalTreatmentUploader.TreatmentWrite.CREATE
            )
        )
        assertEquals(
            "$baseUrl/api/v3/treatments/$identifier",
            JournalTreatmentUploader.treatmentWriteUrl(
                baseUrl,
                identifier,
                JournalTreatmentUploader.TreatmentWrite.UPDATE
            )
        )
    }

    @Test
    fun aV3ConflictWhenRetryingARapidReplacementSavesTheLatestDoseWithPatch() {
        val timestamp = 1_700_000_000_000L
        val baseId = JournalTreatmentUploader.datedIdentifier(423L, timestamp)
        val basalId = NightscoutInsulinIdentity.forUpload(baseId, baseId, basalNote = true)
        val rapidId = NightscoutInsulinIdentity.forUpload(baseId, basalId, basalNote = false)
        val write = JournalTreatmentUploader.treatmentWrite(basalId, rapidId)
        val edit = JSONObject()
            .put("date", timestamp)
            .put("created_at", "2023-11-14T22:13:20.000Z")
            .put("utcOffset", 0)
            .put("eventType", "Correction Bolus")
            .put("insulin", 3.5)
            .put("notes", "Corrected dose")
        val requests = mutableListOf<TreatmentWrite>()
        val code = JournalTreatmentUploader.writeV3Treatment(edit, rapidId, write) { operation, body ->
            requests.add(operation)
            when (operation) {
                TreatmentWrite.CREATE -> {
                    assertEquals(rapidId, body.getString("identifier"))
                    assertEquals(timestamp, body.getLong("date"))
                    409
                }
                TreatmentWrite.UPDATE -> {
                    for (field in listOf("date", "created_at", "utcOffset", "_id", "identifier")) {
                        assertFalse(body.has(field))
                    }
                    assertEquals(3.5, body.getDouble("insulin"), 0.0)
                    assertEquals("Corrected dose", body.getString("notes"))
                    200
                }
            }
        }
        assertEquals(listOf(TreatmentWrite.CREATE, TreatmentWrite.UPDATE), requests)
        assertTrue(JournalTreatmentUploader.isUploadOk(code))
    }

    @Test
    fun aRefusedV3ConflictPatchLeavesTheEditUnacknowledged() {
        for (refusal in listOf(403, 409)) {
            val code = JournalTreatmentUploader.writeV3Treatment(
                JSONObject(), "jng-j-1", TreatmentWrite.CREATE
            ) { operation, _ ->
                if (operation == TreatmentWrite.CREATE) 409 else refusal
            }
            assertEquals(refusal, code)
            assertFalse(JournalTreatmentUploader.isUploadOk(code))
        }
    }

    @Test
    fun aDeleteThatNeverGotAnAnswerWaitsWithoutCountingAgainstTheTombstone() {
        // A server reachable only at home answers nothing for days while away; counting that
        // would drop the tombstone, and the next read at home would bring the treatment back.
        assertEquals(TombstoneAction.WAIT, tombstoneAction(code = -1, attemptsSoFar = 0))
        assertEquals(TombstoneAction.WAIT, tombstoneAction(code = -1, attemptsSoFar = MAX_DELETE_ATTEMPTS))
        assertEquals(TombstoneAction.WAIT, tombstoneAction(code = 502, attemptsSoFar = MAX_DELETE_ATTEMPTS - 1))
        assertEquals(TombstoneAction.WAIT, tombstoneAction(code = 503, attemptsSoFar = 0))
        assertEquals(TombstoneAction.WAIT, tombstoneAction(code = 408, attemptsSoFar = 0))
        assertEquals(TombstoneAction.WAIT, tombstoneAction(code = 429, attemptsSoFar = 0))
    }

    // -- receive endpoint --------------------------------------------------

    @Test
    fun receivingFollowsTheConfiguredApiVersion() {
        val v1 = JournalTreatmentUploader.treatmentFetchUrl("https://ns.example.com", useV3 = false, count = 240)
        assertEquals("https://ns.example.com/api/v1/treatments.json?count=240", v1)

        val v3 = JournalTreatmentUploader.treatmentFetchUrl("https://ns.example.com", useV3 = true, count = 240)
        assertTrue(v3, v3.startsWith("https://ns.example.com/api/v3/treatments?"))
        // v3 counts with limit and has no .json suffix; sending the v1 form is what answered 401.
        assertTrue(v3, v3.contains("limit=240"))
        assertFalse(v3, v3.contains(".json"))
        assertFalse(v3, v3.contains("count="))
    }

    @Test
    fun v3ResultEnvelopeIsUnwrappedForTheImporter() {
        val body = """{"status":200,"result":[{"identifier":"a"},{"identifier":"b"}]}"""
        val array = JSONArray(JournalTreatmentUploader.treatmentsArrayBody(body, useV3 = true))
        assertEquals(2, array.length())
        assertEquals("a", array.getJSONObject(0).getString("identifier"))
    }

    @Test
    fun v1ArraysAndV3HostsAnsweringArraysBothPassThrough() {
        val array = """[{"identifier":"a"}]"""
        assertEquals(array, JournalTreatmentUploader.treatmentsArrayBody(array, useV3 = false))
        assertEquals(array, JournalTreatmentUploader.treatmentsArrayBody(array, useV3 = true))
    }

    @Test
    fun anEnvelopeWithoutResultYieldsAnEmptyArrayRatherThanAParseFailure() {
        assertEquals("[]", JournalTreatmentUploader.treatmentsArrayBody("""{"status":401}""", useV3 = true))
    }

    // -- what a refusal reports --------------------------------------------

    @Test
    fun aRefusedReadReportsThePermissionTheServerNamed() {
        // An upload-only token answers this; the sentence is the actionable part, and
        // it is what distinguishes a missing permission from wrong credentials.
        val body = """{"status":403,"message":"Missing permission api:treatments:read"}"""
        assertEquals("Missing permission api:treatments:read", JournalTreatmentUploader.serverMessage(body))
    }

    @Test
    fun theFailureNamesTheEndpointPathWithoutRepeatingTheHost() {
        assertEquals(
            "/api/v3/treatments",
            JournalTreatmentUploader.endpointPath("https://ns.example.com/api/v3/treatments?limit=240")
        )
    }

    // -- repeating failure logging -----------------------------------------

    @Test
    fun anUnchangedFailureIsLoggedOncePerInterval() {
        val log = JournalTreatmentUploader.RepeatedErrorLog(intervalMillis = 5 * 60_000L)
        val start = 1_000_000L
        assertEquals(0, log.suppressedSince("HTTP 401", start))
        assertEquals(-1, log.suppressedSince("HTTP 401", start + 1_000))
        assertEquals(-1, log.suppressedSince("HTTP 401", start + 2_000))
        // The line that finally speaks says how many it stood in for.
        assertEquals(2, log.suppressedSince("HTTP 401", start + 5 * 60_000L))
    }

    @Test
    fun aDifferentFailureIsNeverHiddenBehindTheOldOnesInterval() {
        val log = JournalTreatmentUploader.RepeatedErrorLog(intervalMillis = 5 * 60_000L)
        val start = 1_000_000L
        assertEquals(0, log.suppressedSince("HTTP 401", start))
        assertEquals(0, log.suppressedSince("HTTP 500", start + 1_000))
    }

    @Test
    fun aSuccessEndsTheEpisodeSoTheNextFailureReportsAtOnce() {
        val log = JournalTreatmentUploader.RepeatedErrorLog(intervalMillis = 5 * 60_000L)
        val start = 1_000_000L
        assertEquals(0, log.suppressedSince("HTTP 401", start))
        assertEquals(-1, log.suppressedSince("HTTP 401", start + 1_000))
        log.reset()
        assertEquals(0, log.suppressedSince("HTTP 401", start + 2_000))
    }

    @Test
    fun aClockThatMovedBackwardsDoesNotSilenceTheLogForever() {
        val log = JournalTreatmentUploader.RepeatedErrorLog(intervalMillis = 5 * 60_000L)
        val start = 1_000_000L
        assertEquals(0, log.suppressedSince("HTTP 401", start))
        assertEquals(0, log.suppressedSince("HTTP 401", start - 60_000L))
    }

    @Test
    fun aFollowerSendsOnlyToTheServerItFollows() {
        val followed = "https://luna29ru.nightscout-jino.ru"
        assertTrue(JournalTreatmentUploader.sameServer(followed, followed))
        // The native side drops an /api tail and adds the scheme; the follower keeps what was typed.
        assertTrue(JournalTreatmentUploader.sameServer(followed, "luna29ru.nightscout-jino.ru/api/v1/"))
        assertTrue(JournalTreatmentUploader.sameServer("https://Luna29ru.Nightscout-Jino.ru/", followed))
        assertFalse(JournalTreatmentUploader.sameServer("https://other.example.org", followed))
        assertFalse(JournalTreatmentUploader.sameServer("", ""))
        assertFalse(JournalTreatmentUploader.sameServer(null, followed))
    }

    /** A token without api:treatments:read answers every read with 403. */
    @Test
    fun aRefusedReceiveDoesNotHoldTheSendsBack() {
        for (wrote in listOf(false, true)) {
            assertTrue(
                JournalTreatmentUploader.treatmentPassOk(
                    sendsOk = true,
                    deletesUnanswered = false,
                    receive = JournalTreatmentUploader.ReceiveResult.REFUSED,
                    wroteThisPass = wrote
                )
            )
        }
    }

    @Test
    fun anUnansweredReceiveBacksOffUnlessThisPassReachedTheServer() {
        assertFalse(
            JournalTreatmentUploader.treatmentPassOk(
                sendsOk = true,
                deletesUnanswered = false,
                receive = JournalTreatmentUploader.ReceiveResult.UNANSWERED,
                wroteThisPass = false
            )
        )
        assertTrue(
            JournalTreatmentUploader.treatmentPassOk(
                sendsOk = true,
                deletesUnanswered = false,
                receive = JournalTreatmentUploader.ReceiveResult.UNANSWERED,
                wroteThisPass = true
            )
        )
    }

    @Test
    fun failedSendsAndUnansweredDeletesStillBackOff() {
        assertFalse(
            JournalTreatmentUploader.treatmentPassOk(
                sendsOk = false,
                deletesUnanswered = false,
                receive = JournalTreatmentUploader.ReceiveResult.DONE,
                wroteThisPass = true
            )
        )
        assertFalse(
            JournalTreatmentUploader.treatmentPassOk(
                sendsOk = true,
                deletesUnanswered = true,
                receive = JournalTreatmentUploader.ReceiveResult.DONE,
                wroteThisPass = true
            )
        )
    }
}
