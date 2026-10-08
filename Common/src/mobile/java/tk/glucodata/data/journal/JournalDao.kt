package tk.glucodata.data.journal

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

data class JournalEntryKeyRow(
    val id: Long,
    val recoveryId: String?,
)

@Dao
interface JournalDao {
    @Query("SELECT COALESCE((SELECT seq FROM sqlite_sequence WHERE name = 'journal_foods'), 0) + 1")
    suspend fun nextFoodId(): Long

    @Query("SELECT * FROM journal_entries ORDER BY timestamp DESC, id DESC")
    fun observeEntries(): Flow<List<JournalEntryEntity>>

    @Query("SELECT * FROM journal_entries WHERE id = :id LIMIT 1")
    suspend fun getEntryById(id: Long): JournalEntryEntity?

    @Query("SELECT * FROM journal_entries WHERE sourceRecordId = :sourceRecordId LIMIT 1")
    suspend fun getEntryBySourceRecordId(sourceRecordId: String): JournalEntryEntity?

    @Query(
        "SELECT EXISTS(SELECT 1 FROM journal_entries WHERE source = 'health_connect' AND entryType = 'activity' " +
            "AND sourceRecordId GLOB 'health_connect:exercise:*' AND title = :legacyTitle " +
            "AND (originSource IS NULL OR originSource = 'health_connect') AND timestamp >= :since)"
    )
    suspend fun hasLegacyHealthConnectExerciseTitles(since: Long, legacyTitle: String): Boolean

    @Query(
        "UPDATE journal_entries SET title = :title, updatedAt = MAX(updatedAt + 1, :updatedAt) WHERE sourceRecordId = :sourceRecordId " +
            "AND source = 'health_connect' AND entryType = 'activity' AND title = :legacyTitle " +
            "AND (originSource IS NULL OR originSource = 'health_connect')"
    )
    suspend fun renameLegacyHealthConnectExercise(sourceRecordId: String, legacyTitle: String, title: String, updatedAt: Long): Int

    @Query("SELECT * FROM journal_entries WHERE recoveryId = :recoveryId LIMIT 1")
    suspend fun getEntryByRecoveryId(recoveryId: String): JournalEntryEntity?

    @Query("SELECT * FROM journal_entries WHERE sourceRecordId IN (:sourceRecordIds)")
    suspend fun getEntriesBySourceRecordIds(sourceRecordIds: List<String>): List<JournalEntryEntity>

    @Query("SELECT * FROM journal_entries WHERE recoveryId IN (:recoveryIds)")
    suspend fun getEntriesByRecoveryIds(recoveryIds: List<String>): List<JournalEntryEntity>

    @Query(
        "SELECT * FROM journal_entries WHERE nsRemoteId = :nsRemoteId AND entryType = :entryType " +
            "ORDER BY createdAt ASC, id ASC"
    )
    suspend fun getEntriesByNightscoutRemoteIdAndType(
        nsRemoteId: String,
        entryType: String,
    ): List<JournalEntryEntity>

    @Query("SELECT * FROM journal_entries ORDER BY timestamp ASC, id ASC")
    suspend fun getEntries(): List<JournalEntryEntity>

    @Query("SELECT id, recoveryId FROM journal_entries WHERE timestamp < :sinceMillis ORDER BY id ASC")
    suspend fun getEntryKeysBefore(sinceMillis: Long): List<JournalEntryKeyRow>

    @Query("SELECT * FROM journal_entries WHERE timestamp >= :sinceMillis ORDER BY timestamp ASC, id ASC")
    suspend fun getEntriesSince(sinceMillis: Long): List<JournalEntryEntity>

    @Query("SELECT * FROM journal_entries WHERE id > :afterId ORDER BY id ASC LIMIT :limit")
    suspend fun getRecoveryEntriesPage(afterId: Long, limit: Int): List<JournalEntryEntity>

    @Query("SELECT * FROM journal_entries WHERE timestamp BETWEEN :startMillis AND :endMillis ORDER BY timestamp ASC, id ASC")
    suspend fun getEntriesBetween(startMillis: Long, endMillis: Long): List<JournalEntryEntity>

    // Keyset pages over the timestamp index, without growing OFFSET scans.
    // The cursor is exclusive and uses the ID to break timestamp ties.
    @Query(
        "SELECT * FROM journal_entries WHERE timestamp >= :startMillis AND timestamp < :endMillis " +
            "AND entryType IN (:entryTypes) AND timestamp <= :cursorTimestamp " +
            "AND (timestamp < :cursorTimestamp OR id < :cursorId) " +
            "ORDER BY timestamp DESC, id DESC LIMIT :limit"
    )
    suspend fun getWebTreatmentsNewest(
        startMillis: Long, endMillis: Long, entryTypes: List<String>,
        cursorTimestamp: Long, cursorId: Long, limit: Int
    ): List<JournalEntryEntity>

    @Query(
        "SELECT * FROM journal_entries WHERE timestamp >= :startMillis AND timestamp < :endMillis " +
            "AND entryType IN (:entryTypes) AND timestamp >= :cursorTimestamp " +
            "AND (timestamp > :cursorTimestamp OR id > :cursorId) " +
            "ORDER BY timestamp ASC, id ASC LIMIT :limit"
    )
    suspend fun getWebTreatmentsOldest(
        startMillis: Long, endMillis: Long, entryTypes: List<String>,
        cursorTimestamp: Long, cursorId: Long, limit: Int
    ): List<JournalEntryEntity>

    @Query(
        "SELECT * FROM journal_entries WHERE source = :source AND timestamp BETWEEN :startMillis AND :endMillis " +
            "ORDER BY timestamp ASC, id ASC"
    )
    suspend fun getEntriesBySourceBetween(
        source: String,
        startMillis: Long,
        endMillis: Long
    ): List<JournalEntryEntity>

    /**
     * Blood-glucose measurements the user entered: fingersticks, and nothing else.
     *
     * Not "entries that have a glucose value". An insulin dose or a meal placed by
     * tapping the chart stores the sensor value it was anchored to — that is how the
     * dose calculator and the IOB anchor know what the user was at — and selecting on
     * the column alone turned every such tap into a calibration point at the sensor's
     * own value: a droplet on the line, saying the sensor agrees with itself.
     */
    @Query(
        "SELECT * FROM journal_entries WHERE entryType = 'fingerstick' AND glucoseValueMgDl IS NOT NULL " +
            "AND timestamp >= :startMillis ORDER BY timestamp ASC, id ASC"
    )
    suspend fun getGlucoseEntriesSince(startMillis: Long): List<JournalEntryEntity>

    /**
     * The same finger sticks by id, regardless of age: calibration
     * reconciliation has to tell a deleted or re-typed entry from one that
     * merely fell outside its lookback.
     */
    @Query(
        "SELECT * FROM journal_entries WHERE entryType = 'fingerstick' AND glucoseValueMgDl IS NOT NULL " +
            "AND id IN (:ids) ORDER BY timestamp ASC, id ASC"
    )
    suspend fun getGlucoseEntriesByIds(ids: List<Long>): List<JournalEntryEntity>

    @Query("SELECT COUNT(*) FROM journal_entries WHERE entryType = :entryType")
    suspend fun countEntriesByType(entryType: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEntry(entry: JournalEntryEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEntries(entries: List<JournalEntryEntity>)

    @Delete
    suspend fun deleteEntry(entry: JournalEntryEntity)

    @Query("DELETE FROM journal_entries WHERE id = :id")
    suspend fun deleteEntryById(id: Long)

    @Query("DELETE FROM journal_entries WHERE sourceRecordId IN (:sourceRecordIds)")
    suspend fun deleteEntriesBySourceRecordIds(sourceRecordIds: List<String>)

    @Query("DELETE FROM journal_entries")
    suspend fun deleteAllEntries()

    @Query("SELECT * FROM clone_journal_tombstones WHERE deletedAt >= :sinceMillis ORDER BY deletedAt ASC, entryId ASC")
    suspend fun getCloneJournalTombstonesSince(sinceMillis: Long): List<CloneJournalTombstoneEntity>

    @Query("SELECT * FROM clone_journal_tombstones ORDER BY deletedAt ASC, entryId ASC")
    suspend fun getCloneJournalTombstones(): List<CloneJournalTombstoneEntity>

    @Query(
        "SELECT * FROM clone_journal_tombstones " +
            "WHERE deletedAt > :afterDeletedAt OR (deletedAt = :afterDeletedAt AND entryId > :afterEntryId) " +
            "ORDER BY deletedAt ASC, entryId ASC LIMIT :limit"
    )
    suspend fun getRecoveryCloneJournalTombstonesPage(
        afterDeletedAt: Long,
        afterEntryId: Long,
        limit: Int,
    ): List<CloneJournalTombstoneEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCloneJournalTombstone(tombstone: CloneJournalTombstoneEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCloneJournalTombstones(tombstones: List<CloneJournalTombstoneEntity>)

    @Query("DELETE FROM clone_journal_tombstones WHERE entryId = :entryId")
    suspend fun deleteCloneJournalTombstone(entryId: Long)

    @Query("DELETE FROM clone_journal_tombstones")
    suspend fun deleteAllCloneJournalTombstones()

    @Query(
        "SELECT * FROM clone_journal_recovery_tombstones " +
            "WHERE deletedAt > :afterDeletedAt " +
            "OR (deletedAt = :afterDeletedAt AND stableBaseId > :afterStableBaseId) " +
            "ORDER BY deletedAt ASC, stableBaseId ASC LIMIT :limit"
    )
    suspend fun getRecoveryJournalTombstonesPage(
        afterDeletedAt: Long,
        afterStableBaseId: String,
        limit: Int,
    ): List<CloneJournalRecoveryTombstoneEntity>

    @Query(
        "SELECT * FROM clone_journal_recovery_tombstones " +
            "WHERE stableBaseId = :stableBaseId LIMIT 1"
    )
    suspend fun getRecoveryJournalTombstoneByStableBaseId(
        stableBaseId: String,
    ): CloneJournalRecoveryTombstoneEntity?

    @Query(
        "SELECT * FROM clone_journal_recovery_tombstones " +
            "WHERE recoveryId = :recoveryId LIMIT 1"
    )
    suspend fun getRecoveryJournalTombstoneByRecoveryId(
        recoveryId: String,
    ): CloneJournalRecoveryTombstoneEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRecoveryJournalTombstone(
        tombstone: CloneJournalRecoveryTombstoneEntity,
    )

    @Query(
        "DELETE FROM clone_journal_recovery_tombstones " +
            "WHERE stableBaseId = :stableBaseId " +
            "OR (:recoveryId IS NOT NULL AND recoveryId = :recoveryId)"
    )
    suspend fun deleteRecoveryJournalTombstone(
        stableBaseId: String,
        recoveryId: String?,
    )

    @Query("DELETE FROM clone_journal_recovery_tombstones")
    suspend fun deleteAllRecoveryJournalTombstones()

    @Query("SELECT * FROM journal_insulin_presets ORDER BY isArchived ASC, sortOrder ASC, displayName COLLATE NOCASE ASC")
    fun observeInsulinPresets(): Flow<List<JournalInsulinPresetEntity>>

    @Query("SELECT * FROM journal_insulin_presets WHERE id = :id LIMIT 1")
    suspend fun getInsulinPresetById(id: Long): JournalInsulinPresetEntity?

    @Query("SELECT * FROM journal_insulin_presets")
    suspend fun getInsulinPresets(): List<JournalInsulinPresetEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertInsulinPreset(preset: JournalInsulinPresetEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertInsulinPresets(presets: List<JournalInsulinPresetEntity>)

    @Query("DELETE FROM journal_insulin_presets")
    suspend fun deleteAllInsulinPresets()

    @Query("SELECT COUNT(*) FROM journal_insulin_presets")
    suspend fun countInsulinPresets(): Int

    @Query("DELETE FROM journal_insulin_presets WHERE id = :id")
    suspend fun deleteInsulinPresetById(id: Long)

    @Query("SELECT * FROM journal_foods ORDER BY isArchived ASC, sortOrder ASC, displayName COLLATE NOCASE ASC")
    fun observeFoods(): Flow<List<JournalFoodEntity>>

    @Query("SELECT * FROM journal_foods WHERE id = :id LIMIT 1")
    suspend fun getFoodById(id: Long): JournalFoodEntity?

    @Query("SELECT * FROM journal_foods ORDER BY isArchived ASC, sortOrder ASC, displayName COLLATE NOCASE ASC")
    suspend fun getFoods(): List<JournalFoodEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFood(food: JournalFoodEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFoods(foods: List<JournalFoodEntity>)

    @Query("DELETE FROM journal_foods")
    suspend fun deleteAllFoods()

    @Query("SELECT COUNT(*) FROM journal_foods")
    suspend fun countFoods(): Int

    @Query("DELETE FROM journal_foods WHERE id = :id")
    suspend fun deleteFoodById(id: Long)

    @Query("DELETE FROM journal_foods WHERE id IN (:ids)")
    suspend fun deleteFoodsByIds(ids: List<Long>)

    @Query("UPDATE journal_foods SET isArchived = :archived, updatedAt = :now WHERE id IN (:ids)")
    suspend fun setFoodsArchived(ids: List<Long>, archived: Boolean, now: Long)

    @Query("UPDATE journal_foods SET sortOrder = :position, updatedAt = :now WHERE id = :id")
    suspend fun setFoodPosition(id: Long, position: Int, now: Long)

    @Transaction
    suspend fun setFoodOrder(ids: List<Long>, now: Long) {
        ids.forEachIndexed { position, id -> setFoodPosition(id, position, now) }
    }

    @Query(
        """
        SELECT * FROM journal_entries
         WHERE timestamp >= :sinceMillis
           AND (nsUploadedAt IS NULL OR updatedAt > nsUploadedAt)
         ORDER BY timestamp ASC, id ASC
        """
    )
    suspend fun getEntriesNeedingNightscoutUpload(sinceMillis: Long): List<JournalEntryEntity>

    @Query("UPDATE journal_entries SET nsUploadedAt = :uploadedAt, nsRemoteId = :remoteId WHERE id = :id")
    suspend fun markEntryUploadedToNightscout(id: Long, remoteId: String?, uploadedAt: Long)

    /**
     * Settles the user's edit of a row received from Nightscout: [nsUploadedAt] at or after
     * [updatedAt] when the server took it, null when the server's copy stands. Only while the row
     * still holds the edit that was sent; one made meanwhile stays pending for the next pass.
     */
    @Query("UPDATE journal_entries SET nsUploadedAt = :nsUploadedAt WHERE id = :id AND updatedAt = :updatedAt")
    suspend fun settleReceivedNightscoutEdit(id: Long, updatedAt: Long, nsUploadedAt: Long?): Int

    /**
     * [settleReceivedNightscoutEdit] for an edit the server took in a write. The write gave the
     * document a revision this row has not received (lvUploadedAt, see receivedRevisionOf), so it
     * is unknown until the next receive.
     */
    @Query(
        "UPDATE journal_entries SET nsUploadedAt = :nsUploadedAt, lvUploadedAt = NULL " +
            "WHERE id = :id AND updatedAt = :updatedAt"
    )
    suspend fun settleWrittenNightscoutEdit(id: Long, updatedAt: Long, nsUploadedAt: Long): Int

    // Rows received from Nightscout are left out: the documents they stand for are other apps',
    // and an edit of one sets nsUploadedAt only to mark the edit (see nightscoutUploadedAtAfterWrite).
    @Query(
        "SELECT nsRemoteId FROM journal_entries WHERE nsUploadedAt IS NOT NULL AND nsRemoteId IS NOT NULL " +
            "AND source != 'nightscout'"
    )
    suspend fun getOwnUploadedNightscoutRemoteIds(): List<String>

    @Query("SELECT * FROM journal_entries WHERE entryType = :entryType AND source IN (:sources) AND sourceRecordId IS NOT NULL")
    suspend fun getImportedEntriesOfType(entryType: String, sources: List<String>): List<JournalEntryEntity>

    /** The same rows as [getOwnUploadedNightscoutRemoteIds], by row id and time. */
    @Query(
        "SELECT id, timestamp FROM journal_entries WHERE nsUploadedAt IS NOT NULL AND nsRemoteId IS NOT NULL " +
            "AND source != 'nightscout'"
    )
    suspend fun getOwnUploadedNightscoutRows(): List<JournalUploadedRow>

    @Query(
        """
        SELECT * FROM journal_entries
         WHERE timestamp >= :sinceMillis
           AND (lvUploadedAt IS NULL OR updatedAt > lvUploadedAt)
         ORDER BY timestamp ASC, id ASC
        """
    )
    suspend fun getEntriesNeedingLibreviewUpload(sinceMillis: Long): List<JournalEntryEntity>

    @Query("UPDATE journal_entries SET lvUploadedAt = :uploadedAt WHERE id IN (:ids)")
    suspend fun markEntriesUploadedToLibreview(ids: List<Long>, uploadedAt: Long)

    /** Rows other than [entryId] that still stand for this Nightscout document. */
    @Query("SELECT COUNT(*) FROM journal_entries WHERE nsRemoteId = :nsRemoteId AND id != :entryId")
    suspend fun countOtherEntriesWithNightscoutRemoteId(nsRemoteId: String, entryId: Long): Int

    @Query("SELECT * FROM journal_pending_deletes ORDER BY deletedAt ASC")
    suspend fun getPendingNightscoutDeletes(): List<JournalPendingDeleteEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun enqueuePendingNightscoutDelete(tombstone: JournalPendingDeleteEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun enqueuePendingNightscoutDeleteIfAbsent(tombstone: JournalPendingDeleteEntity): Long

    @Query("DELETE FROM journal_pending_deletes WHERE entryId = :entryId")
    suspend fun clearPendingNightscoutDelete(entryId: Long)

    /** Lets go of [entryId]'s tombstone only while it still names [remoteId]. */
    @Query("DELETE FROM journal_pending_deletes WHERE entryId = :entryId AND nsRemoteId = :remoteId")
    suspend fun clearNightscoutDeleteOf(entryId: Long, remoteId: String)

    @Query(
        """
        DELETE FROM journal_pending_deletes
         WHERE entryId = :entryId AND nsRemoteId = :remoteId
           AND EXISTS (SELECT 1 FROM journal_entries WHERE id = :entryId AND nsRemoteId = :remoteId)
        """
    )
    suspend fun clearReusedNightscoutDelete(entryId: Long, remoteId: String): Int

    @Query(
        "UPDATE journal_pending_deletes SET attempts = :attempts, lastAttemptAt = :attemptedAt " +
            "WHERE entryId = :entryId"
    )
    suspend fun recordFailedNightscoutDelete(entryId: Long, attempts: Int, attemptedAt: Long)

    /** When a tombstone whose delete is not sent last had its document looked up. */
    @Query("UPDATE journal_pending_deletes SET lastAttemptAt = :lookedUpAt WHERE entryId = :entryId")
    suspend fun recordNightscoutDeleteLookup(entryId: Long, lookedUpAt: Long)
}

/** A journal row by id and time, for matching it to the Nightscout document it was sent as. */
data class JournalUploadedRow(val id: Long, val timestamp: Long)
