package tk.glucodata.data.journal

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import android.content.Context
import tk.glucodata.Applic
import tk.glucodata.R
import tk.glucodata.data.HistoryDatabase
import tk.glucodata.data.food.FoodLibrary
import tk.glucodata.data.food.FoodLibraryDatabase

class JournalRepository {
    private companion object {
        const val PREFS_NAME = "tk.glucodata_preferences"
        const val DEFAULT_PRESETS_SEEDED_KEY = "journal_default_presets_seeded_v6"
        const val DEFAULT_PRESETS_CURVE_MODEL_KEY = "journal_default_presets_curve_model"
        const val DEFAULT_FOODS_SEEDED_KEY = "journal_default_foods_seeded_v2"
        const val SENDER_ONLY_NOTES_SWEPT_KEY = "journal_aaps_sender_only_notes_swept_v1"
        const val DELETE_CHUNK = 500
    }

    private val database = HistoryDatabase.getInstance(Applic.app)
    private val dao = database.journalDao()
    private val prefs = Applic.app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val foodLibrary = FoodLibrary(database, FoodLibraryDatabase.getInstance(Applic.app))

    // Room runs the query on its own executor, but the map runs wherever the
    // flow is collected — the view model's main-thread scope — so every journal
    // write re-mapped every entry ever written on the main thread. flowOn keeps
    // the mapping with the query.
    fun observeEntries(): Flow<List<JournalEntry>> {
        return observeEntriesWithTempBasal()
            // Temp basal is an AAPS-imported graph segment, not a journal row.
            .map { it.withoutTempBasal() }
            .flowOn(Dispatchers.Default)
    }

    /**
     * Every stored row, temp basal included. Only the chart wants the temp basal segments;
     * everything that lists, counts or doses journal rows uses [observeEntries].
     */
    fun observeEntriesWithTempBasal(): Flow<List<JournalEntry>> {
        return dao.observeEntries()
            .map { entries -> entries.map(JournalEntryEntity::toModel) }
            .flowOn(Dispatchers.Default)
    }

    fun observeInsulinPresets(): Flow<List<JournalInsulinPreset>> {
        return dao.observeInsulinPresets()
            .map { presets -> presets.map(JournalInsulinPresetEntity::toModel) }
            .flowOn(Dispatchers.Default)
    }

    fun observeFoods(): Flow<List<JournalFood>> {
        return foodLibrary.observe().flowOn(Dispatchers.Default)
    }

    suspend fun ensureDefaultInsulinPresets() {
        // A curve model bump must reach already-seeded installs too, or their
        // built-in presets keep the old curve while new doses resolve the new one.
        if (prefs.getBoolean(DEFAULT_PRESETS_SEEDED_KEY, false) &&
            prefs.getInt(DEFAULT_PRESETS_CURVE_MODEL_KEY, 0) >= JournalInsulinCurveCatalogue.MODEL_VERSION
        ) return
        database.withTransaction {
            val existing = dao.getInsulinPresets()
            if (existing.isEmpty()) {
                dao.insertInsulinPresets(defaultPresets())
            } else {
                dao.insertInsulinPresets(mergeBuiltInPresets(existing))
            }
            prefs.edit()
                .putBoolean(DEFAULT_PRESETS_SEEDED_KEY, true)
                .putInt(DEFAULT_PRESETS_CURVE_MODEL_KEY, JournalInsulinCurveCatalogue.MODEL_VERSION)
                .apply()
        }
    }

    /**
     * Saves an entry. The foods a meal was built from go to the food library first, so they
     * are there to pick the next time; a meal of one food keeps the link to it.
     */
    suspend fun upsertEntry(input: JournalEntryInput): Long = upsertEntries(listOf(input)).single()

    /**
     * Writes [inputs] in one transaction: a dose and the meal saved with it are stored together,
     * or neither is. Their row ids, in order. The uploads are woken once all are committed.
     */
    suspend fun upsertEntries(inputs: List<JournalEntryInput>): List<Long> {
        if (inputs.isEmpty()) return emptyList()
        // The food library is a database of its own: its part comes first, outside the transaction.
        val rows = inputs.map { withRememberedFoods(it) }
        val written = database.withTransaction { rows.map { upsertEntryRow(it) } }
        written.forEachIndexed { i, (_, entity, existing) ->
            entity?.let { afterEntryWritten(it, existing, rows[i].source) }
        }
        return written.map { it.first }
    }

    private suspend fun withRememberedFoods(input: JournalEntryInput): JournalEntryInput {
        if (input.foodUses.isEmpty()) return input
        val foodIds = runCatching { foodLibrary.noteUses(input.foodUses) }
            .onFailure { tk.glucodata.Log.stack("JournalRepository", "noteUses", it) }
            .getOrDefault(emptyList())
        return input.withRememberedFoodIds(foodIds)
    }

    internal enum class ActivityWrite { INSERTED, UPDATED, UNCHANGED }

    internal suspend fun hasLegacyHealthConnectExerciseTitles(since: Long): Boolean =
        dao.hasLegacyHealthConnectExerciseTitles(since, tk.glucodata.LEGACY_HEALTH_CONNECT_EXERCISE_TITLE)

    internal suspend fun renameLegacyHealthConnectExercise(recordId: String, title: String) {
        val renamed = dao.renameLegacyHealthConnectExercise(
            recordId, tk.glucodata.LEGACY_HEALTH_CONNECT_EXERCISE_TITLE, title, System.currentTimeMillis(),
        )
        if (renamed > 0) tk.glucodata.Natives.wakebackup()
    }

    internal suspend fun upsertHealthConnectActivity(
        input: JournalEntryInput,
        backfill: Boolean,
    ): ActivityWrite {
        require(input.source == JournalEntrySource.HEALTH_CONNECT &&
            input.type == JournalEntryType.ACTIVITY && !input.sourceRecordId.isNullOrBlank())
        val (_, entity, existing) = upsertEntryRow(input, activityBackfill = backfill)
        if (entity == null) return ActivityWrite.UNCHANGED
        afterEntryWritten(entity, existing, input.source)
        return if (existing == null) ActivityWrite.INSERTED else ActivityWrite.UPDATED
    }

    /**
     * Writes a treatment as Nightscout serves it, unless the row it lands on holds an edit of the
     * user's that the server has not confirmed yet ([receivedCopyMayReplace]). That edit is on its
     * way to the server; writing the server's copy over it would undo it before it is ever sent.
     * A document the server changed since it was received still wins.
     *
     * @param serverRevision the document's revision as the server gives it, if it does
     *        ([JournalTreatmentTransfer.serverModifiedMillis]); kept with the row
     * @return the row id, or null when the row's pending edit was kept
     */
    suspend fun upsertReceivedNightscoutEntry(input: JournalEntryInput, serverRevision: Long?): Long? {
        val (id, entity, existing) = upsertEntryRow(input, received = ReceivedCopy(serverRevision))
        if (entity == null) return null
        afterEntryWritten(entity, existing, input.source)
        return id
    }

    private class ReceivedCopy(val serverRevision: Long?)

    /**
     * One entry's write, joining the caller's transaction: its row id, its row (null when the row
     * was left as it was), the row it replaced. The caller runs [afterEntryWritten] once committed.
     */
    private suspend fun upsertEntryRow(
        input: JournalEntryInput,
        activityBackfill: Boolean? = null,
        received: ReceivedCopy? = null,
    ): Triple<Long, JournalEntryEntity?, JournalEntryEntity?> {
        return database.withTransaction {
            val sourceRecordId = input.sourceRecordId?.takeIf { it.isNotBlank() }
            val recoveryId = CloneJournalIdentity.normalizeRecoveryId(input.recoveryId)
            val nsRemoteId = input.nsRemoteId?.takeIf { it.isNotBlank() }
            val idMatch = input.id?.let { dao.getEntryById(it) }
            val recoveryMatch = recoveryId?.let { dao.getEntryByRecoveryId(it) }
            val sourceMatch = sourceRecordId?.let { dao.getEntryBySourceRecordId(it) }
            val remoteMatches = nsRemoteId?.let {
                dao.getEntriesByNightscoutRemoteIdAndType(it, input.type.storageValue)
            }.orEmpty()
            val remoteMatch = remoteMatches.firstOrNull()
            val overlap = if (idMatch == null && recoveryMatch == null) {
                cloneNightscoutOverlap(
                    sourceMatch = sourceMatch,
                    remoteMatches = remoteMatches,
                    incomingNsRemoteId = nsRemoteId,
                    incomingEntryType = input.type.storageValue,
                )
            } else {
                null
            }
            val existing = existingEntry(
                idMatch = idMatch,
                recoveryMatch = recoveryMatch,
                overlapKeeper = overlap?.keeper,
                sourceMatch = sourceMatch,
                remoteMatch = remoteMatch,
            )
            // The server's copy must not be written over an edit that has not reached the server yet.
            if (received != null && existing != null &&
                !receivedCopyMayReplace(
                    source = existing.source,
                    updatedAt = existing.updatedAt,
                    nsUploadedAt = existing.nsUploadedAt,
                    receivedRevision = receivedRevisionOf(existing.source, existing.lvUploadedAt),
                    serverRevision = received.serverRevision,
                )
            ) {
                return@withTransaction Triple(existing.id, null, existing)
            }
            if (activityBackfill != null && existing != null &&
                (activityBackfill || (existing.source == JournalEntrySource.HEALTH_CONNECT.storageValue &&
                    existing.originSource == JournalEntrySource.MANUAL.storageValue))
            ) {
                return@withTransaction Triple(existing.id, null, existing)
            }
            // Keep the provider key on the row edited by the journal. originSource records
            // that the content is now local so a provider upsertion cannot replace it.
            val editedHealthConnectRow = idMatch?.takeIf {
                input.source == JournalEntrySource.MANUAL &&
                    it.source == JournalEntrySource.HEALTH_CONNECT.storageValue &&
                    it.entryType == JournalEntryType.ACTIVITY.storageValue &&
                    !it.sourceRecordId.isNullOrBlank()
            }
            val writeIdentity = if (editedHealthConnectRow != null) {
                JournalWriteIdentity(JournalEntrySource.HEALTH_CONNECT, editedHealthConnectRow.sourceRecordId)
            } else {
                preserveMirroredJournalIdentity(
                    existingSource = existing?.source,
                    existingSourceRecordId = existing?.sourceRecordId,
                    incomingSource = input.source,
                    incomingSourceRecordId = sourceRecordId,
                )
            }
            val redundantOverlap = overlap?.redundantRows.orEmpty()
            val remoteIdentityMatch = existing?.takeIf {
                it.sourceRecordId != writeIdentity.sourceRecordId &&
                    isSameNightscoutJournalKind(
                        existingNsRemoteId = it.nsRemoteId,
                        incomingNsRemoteId = nsRemoteId,
                        existingEntryType = it.entryType,
                        incomingEntryType = input.type.storageValue,
                    )
            }
            val cloneIdentityMatch = existing?.takeIf {
                isSameCloneJournalRecord(
                    existingSource = it.source,
                    incomingSource = writeIdentity.source,
                    existingSourceRecordId = it.sourceRecordId,
                    incomingSourceRecordId = writeIdentity.sourceRecordId,
                )
            }
            val preservedIdentity = remoteIdentityMatch ?: cloneIdentityMatch
            val now = System.currentTimeMillis()
            val isInsulin = input.type == JournalEntryType.INSULIN
            val preserveCurveSnapshot = isInsulin &&
                existing?.entryType == JournalEntryType.INSULIN.storageValue &&
                existing.amount == input.amount &&
                existing.insulinPresetId == input.insulinPresetId &&
                !existing.insulinCurveJsonSnapshot.isNullOrBlank()
            val resolvedCurve = if (isInsulin && !preserveCurveSnapshot) {
                val amount = input.amount?.takeIf { it.isFinite() && it > 0f }
                val preset = input.insulinPresetId?.let { dao.getInsulinPresetById(it) }?.toModel()
                if (amount != null && preset != null) {
                    preset.resolveCurveForDose(amount, JournalHumanProfile.bodyWeightKg(Applic.app))
                } else {
                    null
                }
            } else {
                null
            }
            // Clone and Nightscout can deliver the same treatment in either
            // order. Preserve the first observed route and storage identity
            // instead of changing icons or creating a duplicate later.
            val storedSource = preservedIdentity?.source ?: writeIdentity.source.storageValue
            val entity = JournalEntryEntity(
                id = existing?.id ?: (input.id ?: 0L),
                timestamp = input.timestamp,
                sensorSerial = input.sensorSerial?.takeIf { it.isNotBlank() },
                entryType = input.type.storageValue,
                title = input.title.trim(),
                note = input.note?.trim()?.takeIf { it.isNotBlank() },
                amount = input.amount,
                glucoseValueMgDl = input.glucoseValueMgDl,
                durationMinutes = input.durationMinutes,
                intensity = input.intensity?.storageValue,
                insulinPresetId = input.insulinPresetId,
                source = storedSource,
                originSource = resolveJournalOriginSource(
                    existingOriginSource = existing?.originSource,
                    storedSource = writeIdentity.source,
                    incomingSource = input.source,
                    incomingOriginSource = if (editedHealthConnectRow != null) {
                        JournalEntrySource.MANUAL
                    } else {
                        input.originSource
                    },
                ),
                sourceRecordId = preservedIdentity?.sourceRecordId ?: writeIdentity.sourceRecordId,
                recoveryId = when {
                    idMatch != null && recoveryMatch != null && idMatch.id != recoveryMatch.id ->
                        idMatch.recoveryId ?: CloneJournalIdentity.newRecoveryId()
                    recoveryId != null -> recoveryId
                    existing?.recoveryId != null -> existing.recoveryId
                    else -> CloneJournalIdentity.newRecoveryId()
                },
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
                foodId = input.foodId,
                proteinGrams = input.proteinGrams?.coerceAtLeast(0f),
                fatGrams = input.fatGrams?.coerceAtLeast(0f),
                nsUploadedAt = nightscoutUploadedAtAfterWrite(
                    storedSource = storedSource,
                    existingSource = existing?.source,
                    existingUpdatedAt = existing?.updatedAt,
                    existingNsUploadedAt = existing?.nsUploadedAt,
                    incomingSource = input.source,
                    now = now,
                ),
                nsRemoteId = nsRemoteId ?: existing?.nsRemoteId,
                insulinCurveJsonSnapshot = when {
                    !isInsulin -> null
                    preserveCurveSnapshot -> existing?.insulinCurveJsonSnapshot
                    else -> resolvedCurve?.points?.let(::serializeJournalCurve)
                },
                insulinCurveProfileId = when {
                    !isInsulin -> null
                    preserveCurveSnapshot -> existing?.insulinCurveProfileId
                    else -> resolvedCurve?.profileId
                },
                insulinCurveModelVersion = when {
                    !isInsulin -> null
                    preserveCurveSnapshot -> existing?.insulinCurveModelVersion
                    else -> resolvedCurve?.modelVersion
                },
                insulinCurveEvidence = when {
                    !isInsulin -> null
                    preserveCurveSnapshot -> existing?.insulinCurveEvidence
                    else -> resolvedCurve?.evidence?.storageValue
                },
                insulinBodyWeightKg = when {
                    !isInsulin -> null
                    preserveCurveSnapshot -> existing?.insulinBodyWeightKg
                    else -> resolvedCurve?.usedBodyWeightKg
                },
                insulinCurveWasApproximated = when {
                    !isInsulin -> false
                    preserveCurveSnapshot -> existing?.insulinCurveWasApproximated ?: true
                    else -> resolvedCurve?.approximated ?: true
                },
                lvUploadedAt = receivedRevisionAfterWrite(
                    storedSource = storedSource,
                    existingSource = existing?.source,
                    existingRevision = existing?.let { receivedRevisionOf(it.source, it.lvUploadedAt) },
                    incomingSource = input.source,
                    serverRevision = received?.serverRevision,
                )
            )
            if (activityBackfill != null && existing != null &&
                entity.copy(updatedAt = existing.updatedAt) == existing
            ) {
                return@withTransaction Triple(existing.id, null, existing)
            }
            val rowId = dao.upsertEntry(entity)
            if (isCloneJournalExportSource(entity.source)) {
                dao.deleteCloneJournalTombstone(rowId)
            }
            // A Clone row can arrive before the sender learns its Nightscout ID while
            // the Nightscout follower imports the same treatment independently. Once
            // both identities meet, retain the first local row and remove only the
            // redundant local copy. This must never create a remote delete tombstone.
            redundantOverlap.forEach { dao.deleteEntryById(it.id) }
            Triple(rowId, entity, existing)
        }
    }

    /** [incomingSource]: who wrote it now; [entity] keeps the source it was first stored under. */
    private fun afterEntryWritten(
        entity: JournalEntryEntity,
        existing: JournalEntryEntity?,
        incomingSource: JournalEntrySource,
    ) {
        val mirroredWrite = isExternalJournalMirrorSource(JournalEntrySource.fromStorage(entity.source))
        if (affectsIob(entity.entryType) || affectsIob(existing?.entryType)) {
            if (mirroredWrite) {
                tk.glucodata.OutboundApiJournalSnapshot.mirroredJournalChanged()
            } else {
                tk.glucodata.OutboundApiJournalSnapshot.journalChanged()
            }
        }
        if (existing == null && entity.entryType == JournalEntryType.INSULIN.storageValue) {
            tk.glucodata.Applic.app?.let { app ->
                tk.glucodata.journal.InsulinReminders.onInsulinEntryWritten(app, entity.toModel())
            }
        }
        if (existing == null && entity.entryType == JournalEntryType.CARBS.storageValue) {
            tk.glucodata.Applic.app?.let { app ->
                tk.glucodata.journal.PreBolusTimer.onCarbsLogged(app, entity.timestamp)
            }
        }
        if (existing == null &&
            entity.entryType == JournalEntryType.INSULIN.storageValue &&
            JournalEntrySource.fromStorage(entity.source) == JournalEntrySource.MANUAL
        ) {
            tk.glucodata.Applic.app?.let { app ->
                tk.glucodata.journal.PreBolusTimer.onInsulinEntrySaved(
                    app,
                    entity.id,
                    entity.timestamp,
                    entity.amount,
                )
            }
        }
        if (entity.glucoseValueMgDl != null || existing?.glucoseValueMgDl != null) {
            tk.glucodata.data.calibration.JournalCalibrationSync.onJournalChanged()
        }
        // Every kind of entry, not only the ones that move IOB: a fingerstick or a note is
        // sent to Nightscout too, and nothing else will wake the uploader for it. What came
        // from another system is never sent back, so importing from one does not wake it.
        if (!mirroredWrite) {
            tk.glucodata.NightscoutUploadWake.afterJournalChange()
            tk.glucodata.share.Clarity.wake()
            if (!affectsIob(entity.entryType) && !affectsIob(existing?.entryType)) {
                tk.glucodata.Natives.wakebackup()
            }
        } else if (isLocalEditOfReceivedTreatment(existing?.source, incomingSource)) {
            // The user's edit of a treatment received from Nightscout goes back to that document.
            tk.glucodata.NightscoutUploadWake.afterJournalChange()
        }
    }

    /** Lets an importer skip a record it already wrote instead of overwriting later edits. */
    suspend fun hasEntryWithSourceRecordId(sourceRecordId: String): Boolean {
        val id = sourceRecordId.trim().takeIf { it.isNotBlank() } ?: return false
        return dao.getEntryBySourceRecordId(id) != null
    }

    /** What one importer has already written in a stretch of time, so it can reconcile. */
    suspend fun entriesFromSourceBetween(
        source: JournalEntrySource,
        startMillis: Long,
        endMillis: Long
    ): List<JournalEntry> {
        return dao.getEntriesBySourceBetween(source.storageValue, startMillis, endMillis)
            .map(JournalEntryEntity::toModel)
    }

    /**
     * Renames an entry an importer can now identify more stably, leaving everything else
     * alone — the point is to keep the row, including edits made to it, not to rewrite it.
     *
     * @return false when the entry is gone or the name is already taken
     */
    suspend fun retagSourceRecordId(entryId: Long, sourceRecordId: String): Boolean {
        val id = sourceRecordId.trim().takeIf { it.isNotBlank() } ?: return false
        return database.withTransaction {
            val existing = dao.getEntryById(entryId) ?: return@withTransaction false
            if (existing.sourceRecordId == id) return@withTransaction true
            if (dao.getEntryBySourceRecordId(id) != null) return@withTransaction false
            dao.upsertEntry(existing.copy(sourceRecordId = id, updatedAt = System.currentTimeMillis()))
            true
        }
    }

    /**
     * Adopts an entry a pen has now confirmed as one of its doses: the row stays, with its
     * amount, its insulin and whatever note was written on it, and takes the dose's stable
     * name and the time the pen measured. Keeping the row rather than replacing it is what
     * saves the note, and Nightscout knows the treatment by that row, so re-timing it there
     * is a correction rather than a second treatment.
     *
     * @return false when the entry is gone, or another row already carries that name
     */
    suspend fun adoptPenDose(
        entryId: Long,
        sourceRecordId: String,
        timestampMillis: Long,
        expectedUnits: Float,
    ): Boolean = adoptHandWrittenEntry(
        entryId, JournalEntryType.INSULIN, JournalEntrySource.PEN, sourceRecordId, timestampMillis, expectedUnits,
    )

    /** [adoptPenDose] for any device importer, for insulin or carbs. */
    suspend fun adoptHandWrittenEntry(
        entryId: Long,
        type: JournalEntryType,
        source: JournalEntrySource,
        sourceRecordId: String,
        timestampMillis: Long,
        expectedUnits: Float,
    ): Boolean {
        // Anything else would also need the glucose side of a change told about it.
        if (type != JournalEntryType.INSULIN && type != JournalEntryType.CARBS) return false
        val id = sourceRecordId.trim().takeIf { it.isNotBlank() } ?: return false
        val adopted = database.withTransaction {
            val existing = dao.getEntryById(entryId) ?: return@withTransaction false
            if (existing.entryType != type.storageValue) return@withTransaction false
            // Only a row still written by hand, and only while it still says what it said
            // when the pairing was worked out: the amount is what decided that pairing, and
            // between proposing and confirming there is a sheet open and time to edit.
            // A dose logged on a Libre reader was written by hand too, so a pen may take it over.
            val handWritten = existing.source == JournalEntrySource.MANUAL.storageValue ||
                (existing.source == JournalEntrySource.READER.storageValue && source == JournalEntrySource.PEN)
            if (!handWritten) return@withTransaction false
            val amount = existing.amount ?: return@withTransaction false
            if ((amount * 10f).roundToInt() != (expectedUnits * 10f).roundToInt()) {
                return@withTransaction false
            }
            val taken = dao.getEntryBySourceRecordId(id)
            // sourceRecordId is unique and the upsert replaces on conflict, so a name
            // already in use has to stop the adoption rather than overwrite that row.
            if (taken != null && taken.id != entryId) return@withTransaction false
            dao.upsertEntry(
                existing.copy(
                    timestamp = timestampMillis,
                    source = source.storageValue,
                    originSource = source.storageValue,
                    sourceRecordId = id,
                    updatedAt = System.currentTimeMillis()
                )
            )
            true
        }
        if (adopted) {
            // The dose moved in time and is insulin, so IOB and the treatment upload both
            // have to look again; updatedAt is what marks the row for a fresh upload.
            tk.glucodata.OutboundApiJournalSnapshot.journalChanged()
            tk.glucodata.share.Clarity.wake()
        }
        return adopted
    }

    /**
     * Removes what an importer wrote under these names.
     *
     * Importers pass every alias a treatment could have been stored under, and most of them
     * match nothing, so what counts is the rows that actually went. Nothing gone, nothing to
     * tell anyone. Rows that came from another system are signalled the way their write was:
     * no Nightscout wake, since nothing is queued for it to send. Waking it anyway closed a
     * loop — the Nightscout follower's own receive pass deleted its stale aliases, that woke
     * the uploader, whose next pass received again — three times a second, redrawing the
     * notification and widgets every time.
     *
     * @return how many rows were deleted
     */
    suspend fun deleteEntriesBySourceRecordIds(sourceRecordIds: List<String>): Int {
        val ids = sourceRecordIds
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        if (ids.isEmpty()) return 0
        val deleted = database.withTransaction {
            val rows = dao.getEntriesBySourceRecordIds(ids)
            if (rows.isNotEmpty()) dao.deleteEntriesBySourceRecordIds(ids)
            rows
        }
        if (deleted.isEmpty()) return 0
        if (sourceRecordDeleteWakesUploads(deleted.map { JournalEntrySource.fromStorage(it.source) })) {
            tk.glucodata.OutboundApiJournalSnapshot.journalChanged()
            tk.glucodata.NightscoutUploadWake.afterJournalChange()
            tk.glucodata.share.Clarity.wake()
        } else {
            tk.glucodata.OutboundApiJournalSnapshot.mirroredJournalChanged()
        }
        if (deleted.any { it.glucoseValueMgDl != null }) {
            tk.glucodata.data.calibration.JournalCalibrationSync.onJournalChanged()
        }
        notifyPreBolusInsulinDeleted(deleted)
        return deleted.size
    }

    /**
     * Deletes the notes earlier imports made out of nothing but AAPS's sender stamp, one per
     * temp basal or profile switch. The parser no longer writes them, so this runs once.
     *
     * @return how many rows were deleted
     */
    suspend fun deleteAapsSenderOnlyNotesOnce(): Int {
        if (prefs.getBoolean(SENDER_ONLY_NOTES_SWEPT_KEY, false)) return 0
        val ids = dao.getImportedEntriesOfType(
            JournalEntryType.NOTE.storageValue,
            listOf(JournalEntrySource.AAPS.storageValue, JournalEntrySource.NIGHTSCOUT.storageValue)
        )
            .filter { JournalTreatmentTransfer.isAapsSenderOnlyNote(it.note) }
            .mapNotNull { it.sourceRecordId }
        // A few hundred a day add up; keep each IN list under SQLite's variable limit.
        val deleted = ids.chunked(DELETE_CHUNK).sumOf { deleteEntriesBySourceRecordIds(it) }
        prefs.edit().putBoolean(SENDER_ONLY_NOTES_SWEPT_KEY, true).apply()
        return deleted
    }

    suspend fun deleteEntry(entryId: Long) {
        var deletedEntry: JournalEntryEntity? = null
        var cloneDeleteQueued = false
        database.withTransaction {
            val existing = dao.getEntryById(entryId)
            deletedEntry = existing
            if (existing != null) {
                cloneDeleteQueued = dao.recordEntryDeletion(existing, System.currentTimeMillis())
            }
            dao.deleteEntryById(entryId)
        }
        if (cloneDeleteQueued || affectsIob(deletedEntry?.entryType)) {
            tk.glucodata.OutboundApiJournalSnapshot.journalChanged()
        }
        if (deletedEntry?.glucoseValueMgDl != null) {
            tk.glucodata.data.calibration.JournalCalibrationSync.onJournalChanged()
        }
        deletedEntry?.let { notifyPreBolusInsulinDeleted(listOf(it)) }
        // A deletion queues a tombstone, which is the uploader's to carry out.
        tk.glucodata.NightscoutUploadWake.afterJournalChange()
        tk.glucodata.share.Clarity.wake()
    }

    /**
     * Deletes every entry, as deleting each one in turn would: Clone peers and Nightscout are
     * told, and what the entries fed (IOB, calibrations from fingersticks) is recomputed. The
     * insulin presets and the food library stay.
     *
     * @return how many entries were deleted
     */
    suspend fun deleteAllEntries(): Int = announceDeletion(database.deleteAllJournalEntries())

    /**
     * Tells Clone peers, Nightscout and the IOB and calibration consumers that [deleted] is gone.
     * Call once the transaction that removed the entries has committed, so what they read back
     * is the state after it.
     *
     * @return how many entries were deleted
     */
    internal fun announceDeletion(deleted: DeletedJournalEntries): Int {
        if (deleted.count == 0) return 0
        if (deleted.cloneTombstoned || deleted.affectsIob) {
            tk.glucodata.OutboundApiJournalSnapshot.journalChanged()
        }
        if (deleted.hadGlucose) {
            tk.glucodata.data.calibration.JournalCalibrationSync.onJournalChanged()
        }
        tk.glucodata.Applic.app?.let { app ->
            tk.glucodata.journal.PreBolusTimer.onAllEntriesDeleted(app)
        }
        tk.glucodata.NightscoutUploadWake.afterJournalChange()
        tk.glucodata.share.Clarity.wake()
        return deleted.count
    }

    private fun notifyPreBolusInsulinDeleted(rows: List<JournalEntryEntity>) {
        val app = tk.glucodata.Applic.app ?: return
        rows.forEach { row ->
            if (row.entryType == JournalEntryType.INSULIN.storageValue) {
                tk.glucodata.journal.PreBolusTimer.onInsulinEntryDeleted(
                    app,
                    row.id,
                    row.timestamp,
                    row.amount,
                )
            }
        }
    }

    /** Applies sender tombstones without turning a receiver-side delete into outbound work. */
    suspend fun deleteMirroredCloneEntriesBySourceRecordIds(sourceRecordIds: List<String>): Int {
        val ids = sourceRecordIds.map(String::trim).filter(String::isNotBlank).distinct()
        if (ids.isEmpty()) return 0
        val deleted = database.withTransaction {
            val rows = dao.getEntriesBySourceRecordIds(ids).filter { row ->
                isCloneJournalSource(JournalEntrySource.fromStorage(row.source))
            }
            rows.forEach { dao.deleteEntryById(it.id) }
            rows
        }
        if (deleted.isEmpty()) return 0
        tk.glucodata.OutboundApiJournalSnapshot.mirroredJournalChanged()
        if (deleted.any { it.glucoseValueMgDl != null }) {
            tk.glucodata.data.calibration.JournalCalibrationSync.onJournalChanged()
        }
        notifyPreBolusInsulinDeleted(deleted)
        return deleted.size
    }

    /** Applies a Clone deletion using its durable identity, with legacy ids as fallback. */
    suspend fun deleteMirroredCloneEntries(
        recoveryIds: List<String>,
        sourceRecordIds: List<String>,
    ): Int {
        val durableIds = recoveryIds.mapNotNull(CloneJournalIdentity::normalizeRecoveryId).distinct()
        val legacyIds = sourceRecordIds.map(String::trim).filter(String::isNotBlank).distinct()
        if (durableIds.isEmpty() && legacyIds.isEmpty()) return 0
        val deleted = database.withTransaction {
            val rows = buildList {
                if (durableIds.isNotEmpty()) addAll(dao.getEntriesByRecoveryIds(durableIds))
                if (legacyIds.isNotEmpty()) addAll(dao.getEntriesBySourceRecordIds(legacyIds))
            }.distinctBy { it.id }.filter { row ->
                isCloneJournalSource(JournalEntrySource.fromStorage(row.source))
            }
            rows.forEach { dao.deleteEntryById(it.id) }
            rows
        }
        if (deleted.isEmpty()) return 0
        tk.glucodata.OutboundApiJournalSnapshot.mirroredJournalChanged()
        if (deleted.any { it.glucoseValueMgDl != null }) {
            tk.glucodata.data.calibration.JournalCalibrationSync.onJournalChanged()
        }
        notifyPreBolusInsulinDeleted(deleted)
        return deleted.size
    }

    suspend fun upsertInsulinPreset(input: JournalInsulinPresetInput): Long {
        val existing = input.id?.let { dao.getInsulinPresetById(it) }
        val requestedProfile = input.curveProfileId?.let(JournalBuiltInCurveProfile::fromStorage)
        val requestedEvidence = requestedProfile
            ?.let { JournalInsulinCurveCatalogue.definition(it).evidence }
            ?: JournalCurveEvidence.UNVERIFIED
        val forceZeroEndpoints = requestedEvidence.requiresZeroEndpoints
        val normalizedCurveJson = input.curveJson
            .takeIf { it.isNotBlank() }
            ?.let(::parseJournalCurve)
            ?.takeIf { it.isNotEmpty() }
            ?.let { serializeJournalCurve(it, forceZeroEndpoints) }
            ?: serializeJournalCurve(defaultJournalCurve(input.onsetMinutes, input.durationMinutes))
        val matchesRequestedProfile = requestedProfile != null &&
            normalizedCurveJson == serializeJournalCurve(
                builtInJournalCurve(requestedProfile),
                forceZeroEndpoints
            )
        val storedProfile = requestedProfile?.takeIf { matchesRequestedProfile }
        val storedEvidence = if (storedProfile == null) {
            JournalCurveEvidence.UNVERIFIED
        } else {
            JournalInsulinCurveCatalogue.definition(storedProfile).evidence
        }
        val entity = JournalInsulinPresetEntity(
            id = existing?.id ?: (input.id ?: 0L),
            displayName = input.displayName.trim(),
            onsetMinutes = input.onsetMinutes.coerceAtLeast(0),
            durationMinutes = input.durationMinutes.coerceAtLeast(input.onsetMinutes.coerceAtLeast(0)),
            accentColor = input.accentColor,
            curveJson = normalizedCurveJson,
            isBuiltIn = existing?.isBuiltIn ?: input.isBuiltIn,
            isArchived = input.isArchived,
            // Whether a dose shows up in IOB is the user's call whatever the
            // evidence; only dose *calculation* is gated on a complete
            // single-dose curve.
            countsTowardIob = input.countsTowardIob,
            sortOrder = input.sortOrder,
            useForCalculation = input.useForCalculation &&
                storedEvidence.supportsPerDoseCalculation,
            curveProfileId = storedProfile?.storageValue,
            curveModelVersion = if (storedProfile == null) 0 else JournalInsulinCurveCatalogue.MODEL_VERSION,
            curveEvidence = storedEvidence.storageValue,
            doseStep = JournalInsulinDosing.storedStep(input.doseStep),
            defaultDose = JournalInsulinDosing.sanitizeDefaultDose(input.defaultDose),
            reminderTimes = JournalInsulinDosing.encodeReminderTimes(
                JournalInsulinDosing.reminderTimesFor(input.countsTowardIob, input.reminderTimes)
            )
        )
        val id = dao.upsertInsulinPreset(entity)
        // Entries snapshot their resolved curve, so edits affect future doses only.
        tk.glucodata.OutboundApiJournalSnapshot.journalChanged()
        return id
    }

    suspend fun deleteInsulinPreset(presetId: Long) {
        dao.deleteInsulinPresetById(presetId)
        tk.glucodata.OutboundApiJournalSnapshot.journalChanged()
    }

    /** Rows this app mirrors from elsewhere; the uploader skips them, so a wake is wasted. */
    private fun isMirroredSource(source: JournalEntrySource): Boolean =
        isExternalJournalMirrorSource(source)

    suspend fun getInsulinPresetsSnapshot(): List<JournalInsulinPreset> {
        return dao.getInsulinPresets().map(JournalInsulinPresetEntity::toModel)
    }

    /** Entries carrying a blood-glucose value, oldest first. */
    suspend fun getGlucoseEntriesSince(startMillis: Long): List<JournalEntry> {
        return dao.getGlucoseEntriesSince(startMillis).map(JournalEntryEntity::toModel)
    }

    /** Finger sticks by id regardless of age; absent ids are deleted or no longer finger sticks. */
    suspend fun getGlucoseEntriesByIds(ids: Collection<Long>): List<JournalEntry> {
        // Chunked under SQLite's bound-variable limit.
        return ids.distinct().chunked(500).flatMap { chunk ->
            dao.getGlucoseEntriesByIds(chunk).map(JournalEntryEntity::toModel)
        }
    }

    suspend fun getEntriesBetweenSnapshot(startMillis: Long, endMillis: Long): List<JournalEntry> {
        return dao.getEntriesBetween(startMillis, endMillis).map(JournalEntryEntity::toModel)
    }

    suspend fun ensureDefaultFoods() {
        if (prefs.getBoolean(DEFAULT_FOODS_SEEDED_KEY, false)) return
        foodLibrary.withWrites {
            database.withTransaction {
                val existing = dao.getFoods()
                if (existing.isEmpty()) {
                    dao.insertFoods(defaultFoods())
                } else {
                    val builtIns = existing.filter { it.isBuiltIn }
                    val missingDefaults = defaultFoods().filter { preset ->
                        builtIns.none { existingFood ->
                            existingFood.sortOrder == preset.sortOrder ||
                                existingFood.displayName.equals(preset.displayName, ignoreCase = true)
                        }
                    }
                    if (missingDefaults.isNotEmpty()) {
                        dao.insertFoods(missingDefaults)
                    }
                }
                prefs.edit().putBoolean(DEFAULT_FOODS_SEEDED_KEY, true).apply()
            }
        }
    }

    suspend fun keepFood(food: tk.glucodata.data.food.FoodItem): Long = foodLibrary.keep(food)

    suspend fun upsertFood(input: JournalFoodInput): Long = foodLibrary.upsert(input)

    suspend fun deleteFood(foodId: Long) = foodLibrary.delete(foodId)

    suspend fun deleteFoods(ids: Set<Long>) = foodLibrary.delete(ids)

    suspend fun undoDeleteFoods(deleted: tk.glucodata.data.food.DeletedFoods) = foodLibrary.undoDelete(deleted)

    suspend fun setFoodsArchived(ids: Set<Long>, archived: Boolean) = foodLibrary.setArchived(ids, archived)

    suspend fun moveFoodsBefore(ids: Set<Long>, beforeId: Long?) = foodLibrary.moveBefore(ids, beforeId)

    /** Adds a table of foods; returns how many were new and how many replaced a food of that name. */
    suspend fun importFoods(foods: List<JournalFoodInput>): Pair<Int, Int> = foodLibrary.import(foods)

    /** The library as it stands, for export. */
    suspend fun foods(): List<JournalFood> = foodLibrary.foods()

    private fun defaultPresets(): List<JournalInsulinPresetEntity> {
        val app = Applic.app
        fun preset(
            nameRes: Int,
            profile: JournalBuiltInCurveProfile,
            color: Int,
            sortOrder: Int,
            archived: Boolean = true,
            countsTowardIob: Boolean = false
        ): JournalInsulinPresetEntity {
            val definition = JournalInsulinCurveCatalogue.definition(profile)
            val curve = definition.variants.minByOrNull { kotlin.math.abs(it.dose - definition.referenceDose) }
                ?.points
                ?: emptyList()
            val onset = JournalInsulinCurveCatalogue.referenceOnsetMinutes(profile)
            val duration = curve.lastOrNull()?.minute ?: 0
            return JournalInsulinPresetEntity(
                displayName = app.getString(nameRes),
                onsetMinutes = onset,
                durationMinutes = duration,
                accentColor = color,
                curveJson = serializeJournalCurve(
                    curve,
                    forceZeroEndpoints = definition.evidence.requiresZeroEndpoints
                ),
                isBuiltIn = true,
                isArchived = archived,
                countsTowardIob = countsTowardIob,
                sortOrder = sortOrder,
                useForCalculation = countsTowardIob && definition.evidence.supportsPerDoseCalculation,
                curveProfileId = profile.storageValue,
                curveModelVersion = JournalInsulinCurveCatalogue.MODEL_VERSION,
                curveEvidence = definition.evidence.storageValue
            )
        }
        return listOf(
            preset(R.string.journal_preset_rapid_generic, JournalBuiltInCurveProfile.RAPID_GENERIC, 0xFF1565C0.toInt(), 0, archived = false, countsTowardIob = true),
            preset(R.string.journal_preset_long_generic, JournalBuiltInCurveProfile.LONG_BASAL_GENERIC, 0xFF6B7C3B.toInt(), 1, archived = false),
            preset(R.string.journal_preset_regular_u100, JournalBuiltInCurveProfile.HUMAN_REGULAR, 0xFF6A1B9A.toInt(), 2, countsTowardIob = true),
            preset(R.string.journal_preset_aspart, JournalBuiltInCurveProfile.ASPART, 0xFF1976D2.toInt(), 3, countsTowardIob = true),
            preset(R.string.journal_preset_lispro, JournalBuiltInCurveProfile.LISPRO, 0xFF00897B.toInt(), 4, countsTowardIob = true),
            preset(R.string.journal_preset_glulisine, JournalBuiltInCurveProfile.GLULISINE, 0xFF00838F.toInt(), 5, countsTowardIob = true),
            preset(R.string.journal_preset_fiasp, JournalBuiltInCurveProfile.FIASP, 0xFF2E7D32.toInt(), 6, countsTowardIob = true),
            preset(R.string.journal_preset_lyumjev, JournalBuiltInCurveProfile.URLI, 0xFF00695C.toInt(), 7, countsTowardIob = true),
            preset(R.string.journal_preset_afrezza, JournalBuiltInCurveProfile.AFREZZA, 0xFFEF6C00.toInt(), 8, countsTowardIob = true),
            preset(R.string.journal_preset_nph_named, JournalBuiltInCurveProfile.NPH, 0xFFE67E22.toInt(), 9, countsTowardIob = true),
            preset(R.string.journal_preset_ultra_long_generic, JournalBuiltInCurveProfile.ULTRA_LONG_BASAL, 0xFF3949AB.toInt(), 10),
            preset(R.string.journal_preset_lantus, JournalBuiltInCurveProfile.GLARGINE_U100, 0xFF5E6C3B.toInt(), 11),
            preset(R.string.journal_preset_toujeo, JournalBuiltInCurveProfile.GLARGINE_U300, 0xFF4E6041.toInt(), 12),
            preset(R.string.journal_preset_levemir, JournalBuiltInCurveProfile.DETEMIR, 0xFF7B6A3C.toInt(), 13),
            preset(R.string.journal_preset_tresiba, JournalBuiltInCurveProfile.DEGLUDEC, 0xFF3949AB.toInt(), 14),
            preset(R.string.journal_preset_awiqli, JournalBuiltInCurveProfile.ICODEC, 0xFF512DA8.toInt(), 15),
            preset(R.string.journal_preset_regular_u500, JournalBuiltInCurveProfile.HUMAN_REGULAR_U500, 0xFF8E244D.toInt(), 16),
            preset(R.string.journal_preset_ryzodeg, JournalBuiltInCurveProfile.RYZODEG_70_30, 0xFF6D4C41.toInt(), 17),
            preset(R.string.journal_preset_aspart_mix_7030, JournalBuiltInCurveProfile.ASPART_MIX_70_30, 0xFF795548.toInt(), 18),
            preset(R.string.journal_preset_lispro_mix_5050, JournalBuiltInCurveProfile.LISPRO_MIX_50_50, 0xFF8D6E63.toInt(), 19),
            preset(R.string.journal_preset_lispro_mix_7525, JournalBuiltInCurveProfile.LISPRO_MIX_75_25, 0xFFA1887F.toInt(), 20),
            preset(R.string.journal_preset_human_mix_7030, JournalBuiltInCurveProfile.HUMAN_MIX_70_30, 0xFF5D4037.toInt(), 21)
        )
    }

    private fun mergeBuiltInPresets(
        existing: List<JournalInsulinPresetEntity>
    ): List<JournalInsulinPresetEntity> {
        return defaultPresets().map { preset ->
            matchExistingBuiltInPreset(preset, existing)
                ?.let { mergeBuiltInPreset(preset, it) }
                ?: preset
        }
    }

    private fun defaultFoods(): List<JournalFoodEntity> {
        val app = Applic.app
        val now = System.currentTimeMillis()
        fun food(
            nameRes: Int,
            carbs: Float,
            protein: Float,
            fat: Float,
            minutes: Int,
            color: Int,
            sortOrder: Int,
            archived: Boolean = false
        ) = JournalFoodEntity(
            displayName = app.getString(nameRes),
            carbsGrams = carbs,
            proteinGrams = protein,
            fatGrams = fat,
            absorptionMinutes = minutes,
            accentColor = color,
            isBuiltIn = true,
            isArchived = archived,
            sortOrder = sortOrder,
            createdAt = now,
            updatedAt = now
        )
        return listOf(
            food(R.string.journal_food_fast_carbs, 15f, 0f, 0f, 30, 0xFF4F7C58.toInt(), 0),
            food(R.string.journal_food_glucose_tabs, 15f, 0f, 0f, 25, 0xFF5B8A61.toInt(), 1),
            food(R.string.journal_food_balanced_meal, 45f, 20f, 15f, 150, 0xFF5F7D4B.toInt(), 2),
            food(R.string.journal_food_fruit_yogurt, 30f, 8f, 3f, 95, 0xFF4F7F6B.toInt(), 3),
            food(R.string.journal_food_oats_cereal, 45f, 12f, 8f, 150, 0xFF6F7E4C.toInt(), 4),
            food(R.string.journal_food_rice_pasta, 70f, 15f, 8f, 180, 0xFF7D6F46.toInt(), 5),
            food(R.string.journal_food_slow_meal, 60f, 25f, 25f, 270, 0xFF8A7347.toInt(), 6),
            food(R.string.journal_food_pizza, 60f, 25f, 30f, 330, 0xFF8A5F3F.toInt(), 7),
            food(R.string.journal_food_burger_fries, 75f, 30f, 35f, 360, 0xFF8A5838.toInt(), 8),
            food(R.string.journal_food_low_carb_plate, 8f, 45f, 25f, 300, 0xFF55705D.toInt(), 9),
            food(R.string.journal_food_dessert, 35f, 6f, 18f, 210, 0xFF7C5F72.toInt(), 10),
            food(R.string.journal_food_protein_snack, 10f, 25f, 8f, 180, 0xFF6F6650.toInt(), 11)
        )
    }
}

/**
 * Which row an incoming entry is the same entry as, in the order the identities are trusted.
 *
 * Split out of [JournalRepository.upsertEntry] because that is the whole of what makes a repeated
 * command idempotent, and nothing tested it: a watch that re-sends an add (#511) relies on
 * `sourceRecordId` landing here and matching the row it wrote the first time.
 *
 * The order is deliberate and not alphabetical. An explicit id is the strongest claim, a clone
 * recovery id is next, then the clone/Nightscout overlap (which resolves two rows the server already
 * ties together), then the source's own record id, and only then a Nightscout remote id -- the
 * weakest, because the server can hand one document several ids.
 */
internal fun existingEntry(
    idMatch: JournalEntryEntity?,
    recoveryMatch: JournalEntryEntity?,
    overlapKeeper: JournalEntryEntity?,
    sourceMatch: JournalEntryEntity?,
    remoteMatch: JournalEntryEntity?,
): JournalEntryEntity? =
    idMatch ?: recoveryMatch ?: overlapKeeper ?: sourceMatch ?: remoteMatch

internal fun matchExistingBuiltInPreset(
    newPreset: JournalInsulinPresetEntity,
    existing: List<JournalInsulinPresetEntity>
): JournalInsulinPresetEntity? {
    val builtIns = existing.filter { it.isBuiltIn }
    newPreset.curveProfileId?.let { profileId ->
        builtIns.firstOrNull { it.curveProfileId == profileId }?.let { return it }
    }
    builtIns.firstOrNull { it.displayName == newPreset.displayName }?.let { return it }
    val bySortOrder = builtIns.associateBy { it.sortOrder }
    if ((0..10).all(bySortOrder::containsKey) && newPreset.sortOrder <= 10) {
        return bySortOrder[newPreset.sortOrder]
    }
    val legacySortOrder = when (newPreset.sortOrder) {
        0 -> 1
        1 -> 4
        2 -> 2
        7 -> 0
        9 -> 3
        10 -> 5
        else -> null
    }
    return legacySortOrder?.let(bySortOrder::get)
}

/**
 * Folds a freshly built default onto the row a user already has. Name, colour
 * and position always follow the default; the user's toggles and archive state
 * are theirs. The curve moves only when it is provably not the user's work:
 * a source-backed preset on an older model version, or a legacy built-in still
 * carrying the exact generated shape it was seeded with. Anything else stays as
 * an unverified custom curve.
 */
internal fun mergeBuiltInPreset(
    newPreset: JournalInsulinPresetEntity,
    existing: JournalInsulinPresetEntity
): JournalInsulinPresetEntity {
    val merged = existing.copy(
        displayName = newPreset.displayName,
        accentColor = newPreset.accentColor,
        sortOrder = newPreset.sortOrder
    )
    val profile = newPreset.curveProfileId?.let(JournalBuiltInCurveProfile::fromStorage)
    val staleSourceCurve = profile != null &&
        existing.curveProfileId == newPreset.curveProfileId &&
        existing.curveModelVersion in 1 until JournalInsulinCurveCatalogue.MODEL_VERSION
    val untouchedLegacyCurve = profile != null &&
        existing.curveProfileId == null &&
        runCatching { serializeJournalCurve(legacyGeneratedJournalCurve(profile)) }
            .getOrNull() == existing.curveJson
    if (!staleSourceCurve && !untouchedLegacyCurve) return merged
    val evidence = JournalCurveEvidence.fromStorage(newPreset.curveEvidence)
    return merged.copy(
        onsetMinutes = newPreset.onsetMinutes,
        durationMinutes = newPreset.durationMinutes,
        curveJson = newPreset.curveJson,
        curveProfileId = newPreset.curveProfileId,
        curveModelVersion = newPreset.curveModelVersion,
        curveEvidence = newPreset.curveEvidence,
        useForCalculation = existing.useForCalculation && evidence.supportsPerDoseCalculation
    )
}

internal fun isSameNightscoutJournalKind(
    existingNsRemoteId: String?,
    incomingNsRemoteId: String?,
    existingEntryType: String,
    incomingEntryType: String,
): Boolean = incomingNsRemoteId != null &&
    existingNsRemoteId == incomingNsRemoteId &&
    existingEntryType == incomingEntryType

internal fun isSameCloneJournalRecord(
    existingSource: String,
    incomingSource: JournalEntrySource,
    existingSourceRecordId: String?,
    incomingSourceRecordId: String?,
): Boolean = existingSourceRecordId != null &&
    existingSourceRecordId == incomingSourceRecordId &&
    isCloneJournalSource(JournalEntrySource.fromStorage(existingSource)) &&
    isCloneJournalSource(incomingSource)

internal data class JournalWriteIdentity(
    val source: JournalEntrySource,
    val sourceRecordId: String?,
)

internal fun preserveMirroredJournalIdentity(
    existingSource: String?,
    existingSourceRecordId: String?,
    incomingSource: JournalEntrySource,
    incomingSourceRecordId: String?,
): JournalWriteIdentity {
    val storedSource = existingSource?.let(JournalEntrySource::fromStorage)
    // An edited reader entry still stands for its reader record, so a later import skips it.
    val editedReaderRow = storedSource == JournalEntrySource.READER && incomingSource == JournalEntrySource.MANUAL
    return if (storedSource != null && (isExternalJournalMirrorSource(storedSource) || editedReaderRow)) {
        JournalWriteIdentity(storedSource, existingSourceRecordId)
    } else {
        JournalWriteIdentity(incomingSource, incomingSourceRecordId)
    }
}

/** Only a deleted row of this device's own is anything for the uploaders to act on. */
internal fun sourceRecordDeleteWakesUploads(deletedSources: Collection<JournalEntrySource>): Boolean =
    deletedSources.any { !isExternalJournalMirrorSource(it) }

internal fun isExternalJournalMirrorSource(source: JournalEntrySource): Boolean =
    source == JournalEntrySource.AAPS ||
        source == JournalEntrySource.NIGHTSCOUT ||
        source == JournalEntrySource.API ||
        isCloneJournalSource(source)

internal fun isCloneJournalSource(source: JournalEntrySource): Boolean = when (source) {
    JournalEntrySource.CLONE,
    JournalEntrySource.CLONE_LOCAL_ICE,
    JournalEntrySource.CLONE_TURN -> true
    else -> false
}

internal fun isCloneJournalExportSource(source: String): Boolean = when (JournalEntrySource.fromStorage(source)) {
    JournalEntrySource.MANUAL,
    JournalEntrySource.HEALTH_CONNECT,
    JournalEntrySource.METER,
    JournalEntrySource.PEN,
    JournalEntrySource.READER -> true
    else -> false
}

internal fun resolveJournalOriginSource(
    existingOriginSource: String?,
    storedSource: JournalEntrySource,
    incomingSource: JournalEntrySource,
    incomingOriginSource: JournalEntrySource?,
): String? = if (isExternalJournalMirrorSource(storedSource)) {
    incomingOriginSource?.storageValue ?: existingOriginSource
} else {
    (incomingOriginSource ?: incomingSource).storageValue
}

internal data class JournalOverlap(
    val keeper: JournalEntryEntity,
    val redundantRows: List<JournalEntryEntity>,
)

internal fun cloneNightscoutOverlap(
    sourceMatch: JournalEntryEntity?,
    remoteMatches: List<JournalEntryEntity>,
    incomingNsRemoteId: String?,
    incomingEntryType: String,
): JournalOverlap? {
    if (sourceMatch == null || incomingNsRemoteId == null) return null
    if (sourceMatch.entryType != incomingEntryType) return null
    val overlapping = remoteMatches.filter { candidate ->
        candidate.id != sourceMatch.id &&
            candidate.nsRemoteId == incomingNsRemoteId &&
            candidate.entryType == incomingEntryType &&
            isCloneNightscoutPair(sourceMatch.source, candidate.source)
    }
    if (overlapping.isEmpty()) return null
    val allRows = listOf(sourceMatch) + overlapping
    val keeper = allRows.reduce { first, second ->
        if (isEarlierJournalRow(first.createdAt, first.id, second.createdAt, second.id)) first else second
    }
    return JournalOverlap(keeper, allRows.filter { it.id != keeper.id })
}

internal fun isCloneNightscoutPair(firstSource: String, secondSource: String): Boolean {
    val first = JournalEntrySource.fromStorage(firstSource)
    val second = JournalEntrySource.fromStorage(secondSource)
    return (isCloneJournalSource(first) && second == JournalEntrySource.NIGHTSCOUT) ||
        (first == JournalEntrySource.NIGHTSCOUT && isCloneJournalSource(second))
}

internal fun isEarlierJournalRow(
    firstCreatedAt: Long,
    firstId: Long,
    secondCreatedAt: Long,
    secondId: Long,
): Boolean = firstCreatedAt < secondCreatedAt ||
    (firstCreatedAt == secondCreatedAt && firstId <= secondId)

internal fun JournalEntryEntity.nightscoutDeleteRemoteId(): String? =
    nightscoutDeleteRemoteId(source, nsRemoteId)

/**
 * The Nightscout document a deleted row leaves a tombstone for, if any.
 *
 * This app's own rows, and rows received from Nightscout itself: the user deleted what
 * Nightscout holds, and without a tombstone the next read of the server (the uploader's
 * receive, or the follower) brings it straight back. With sending on, the uploader deletes it
 * there too; with sending off, the tombstone only keeps it from being received again.
 * Rows mirrored from AAPS, the API or Clone are another system's to delete: never here.
 */
internal fun nightscoutDeleteRemoteId(source: String, nsRemoteId: String?): String? {
    val entrySource = JournalEntrySource.fromStorage(source)
    if (entrySource != JournalEntrySource.NIGHTSCOUT && isExternalJournalMirrorSource(entrySource)) return null
    return nsRemoteId?.takeIf { it.isNotBlank() }
}

/*
 * A row received from Nightscout (source NIGHTSCOUT) keeps its edit state in the columns this
 * app's own rows keep their upload state in, so no schema change is needed:
 *
 *   nsUploadedAt null                    as received: the server's copy, which a receive replaces
 *   updatedAt > nsUploadedAt             the user's edit, not yet confirmed by the server
 *   nsUploadedAt 0                       the user's edit, kept here and not sent
 *                                        ([NIGHTSCOUT_EDIT_KEPT_LOCAL]); still unconfirmed, so a
 *                                        receive leaves it alone as it does a pending one
 *   updatedAt <= nsUploadedAt            the edit, confirmed; the next receive is the server's
 *                                        copy again and puts nsUploadedAt back to null
 *
 * and the document's revision as it was last received in lvUploadedAt, which such a row never
 * uses otherwise (LibreView is not sent mirrored rows): the server's srvModified, else the
 * writer's updated_at, null when it gives neither or since an edit was written to it. Both clocks
 * stay apart: whether the user edited the row is read from the row's own times (this phone's),
 * whether the server changed the document from its revisions (the server's), compared only with
 * each other, so a server whose clock is ahead of the phone's does not read as having changed a
 * document after every edit.
 *
 * Such a row is never one of this app's own uploads: JournalDao's own-upload queries leave the
 * source out, and the uploader writes back to the document the row came from, never a new one.
 */

/** The revision of the document a row was received from, as last received; null when unknown. */
internal fun receivedRevisionOf(source: String, lvUploadedAt: Long?): Long? =
    lvUploadedAt.takeIf { source == JournalEntrySource.NIGHTSCOUT.storageValue }

/**
 * The received revision kept after a write: the one a receive brings ([serverRevision]), the one
 * the row had for the user's edit of it (the base that edit was made on), else unknown. Rows of
 * every other source are written without one.
 */
internal fun receivedRevisionAfterWrite(
    storedSource: String,
    existingSource: String?,
    existingRevision: Long?,
    incomingSource: JournalEntrySource,
    serverRevision: Long?,
): Long? = when {
    storedSource != JournalEntrySource.NIGHTSCOUT.storageValue -> null
    incomingSource == JournalEntrySource.NIGHTSCOUT -> serverRevision
    isLocalEditOfReceivedTreatment(existingSource, incomingSource) -> existingRevision
    else -> null
}

/**
 * Whether the server changed a document since it was received: its revision now, [serverRevision],
 * is not the one the row was received at, [receivedRevision]. Unknown when either is missing.
 */
internal fun serverChangedSinceReceived(receivedRevision: Long?, serverRevision: Long?): Boolean =
    receivedRevision != null && serverRevision != null && serverRevision != receivedRevision

/**
 * nsUploadedAt of a received row whose edit is not sent: the document is a loop system's
 * ([JournalTreatmentTransfer.isLoopSystemDocument]), or the server refused the edit or failed on
 * it too often. A further edit of the row is sent again.
 */
internal const val NIGHTSCOUT_EDIT_KEPT_LOCAL = 0L

/** Whether a row received from Nightscout holds an edit that is kept here and not sent. */
internal fun isNightscoutEditKeptLocal(source: String, nsUploadedAt: Long?): Boolean =
    source == JournalEntrySource.NIGHTSCOUT.storageValue && nsUploadedAt == NIGHTSCOUT_EDIT_KEPT_LOCAL

/** Whether a write to a row received from Nightscout is the user's own edit of it. */
internal fun isLocalEditOfReceivedTreatment(existingSource: String?, incomingSource: JournalEntrySource): Boolean =
    existingSource == JournalEntrySource.NIGHTSCOUT.storageValue && !isExternalJournalMirrorSource(incomingSource)

/** Whether a row received from Nightscout holds an edit of the user's the server has not confirmed. */
internal fun hasPendingNightscoutEdit(source: String, updatedAt: Long, nsUploadedAt: Long?): Boolean =
    source == JournalEntrySource.NIGHTSCOUT.storageValue && nsUploadedAt != null && updatedAt > nsUploadedAt

/**
 * Whether a receive may write the server's copy over this row: always, unless the row holds a
 * pending edit ([hasPendingNightscoutEdit]); then only when the server changed the document since
 * the row was received ([serverChangedSinceReceived]), in which case the server wins. Where that
 * cannot be told, the edit is kept, to be sent.
 */
internal fun receivedCopyMayReplace(
    source: String,
    updatedAt: Long,
    nsUploadedAt: Long?,
    receivedRevision: Long?,
    serverRevision: Long?,
): Boolean = !hasPendingNightscoutEdit(source, updatedAt, nsUploadedAt) ||
    serverChangedSinceReceived(receivedRevision, serverRevision)

/**
 * nsUploadedAt after a write. Rows of every other source keep theirs: it is the uploader's to set.
 * A row received from Nightscout is back in step with the server whenever another system's copy
 * is written to it (a receive, above all); the user's edit of it marks it pending
 * (updatedAt > nsUploadedAt, updatedAt being [now]) until the uploader hears the server took it.
 */
internal fun nightscoutUploadedAtAfterWrite(
    storedSource: String,
    existingSource: String?,
    existingUpdatedAt: Long?,
    existingNsUploadedAt: Long?,
    incomingSource: JournalEntrySource,
    now: Long,
): Long? {
    if (storedSource != JournalEntrySource.NIGHTSCOUT.storageValue) return existingNsUploadedAt
    if (existingUpdatedAt == null || !isLocalEditOfReceivedTreatment(existingSource, incomingSource)) return null
    // When the row last said what the server says (received, confirmed, or the mark an earlier
    // edit set), and before now in any case, so the edit reads as pending. An edit that was kept
    // here gives way to the new one, which is sent.
    val mark = existingNsUploadedAt?.takeIf { it != NIGHTSCOUT_EDIT_KEPT_LOCAL } ?: existingUpdatedAt
    return minOf(mark, now - 1)
}

private fun JournalEntryEntity.toModel(): JournalEntry {
    return JournalEntry(
        id = id,
        timestamp = timestamp,
        sensorSerial = sensorSerial,
        type = JournalEntryType.fromStorage(entryType),
        title = title,
        note = note,
        amount = amount,
        glucoseValueMgDl = glucoseValueMgDl,
        durationMinutes = durationMinutes,
        intensity = JournalIntensity.fromStorage(intensity),
        insulinPresetId = insulinPresetId,
        foodId = foodId,
        proteinGrams = proteinGrams,
        fatGrams = fatGrams,
        source = JournalEntrySource.fromStorage(source),
        sourceRecordId = sourceRecordId,
        createdAt = createdAt,
        updatedAt = updatedAt,
        originSource = originSource?.let(JournalEntrySource::fromStorage),
        insulinCurveJsonSnapshot = insulinCurveJsonSnapshot,
        insulinCurveProfileId = insulinCurveProfileId,
        insulinCurveModelVersion = insulinCurveModelVersion,
        insulinCurveEvidence = insulinCurveEvidence?.let { JournalCurveEvidence.fromStorage(it) },
        insulinBodyWeightKg = insulinBodyWeightKg,
        insulinCurveWasApproximated = insulinCurveWasApproximated
    )
}

private fun JournalInsulinPresetEntity.toModel(): JournalInsulinPreset {
    return JournalInsulinPreset(
        id = id,
        displayName = displayName,
        onsetMinutes = onsetMinutes,
        durationMinutes = durationMinutes,
        accentColor = accentColor,
        curveJson = curveJson,
        isBuiltIn = isBuiltIn,
        isArchived = isArchived,
        countsTowardIob = countsTowardIob,
        sortOrder = sortOrder,
        useForCalculation = useForCalculation,
        curveProfileId = curveProfileId,
        curveModelVersion = curveModelVersion,
        curveEvidence = JournalCurveEvidence.fromStorage(curveEvidence),
        scientificName = curveProfileId
            ?.let(JournalBuiltInCurveProfile::fromStorage)
            ?.let(JournalInsulinCurveCatalogue::scientificName),
        doseStep = JournalInsulinDosing.sanitizeStep(doseStep),
        defaultDose = JournalInsulinDosing.sanitizeDefaultDose(defaultDose),
        reminderTimes = JournalInsulinDosing.decodeReminderTimes(reminderTimes)
    )
}


/** Usage eligibility does not determine whether the saved meal contains a single food. */
internal fun JournalEntryInput.withRememberedFoodIds(foodIds: List<Long>): JournalEntryInput = copy(
    foodId = if (foodItemCount == 1) foodIds.singleOrNull() ?: foodId else null,
    foodUses = emptyList()
)
