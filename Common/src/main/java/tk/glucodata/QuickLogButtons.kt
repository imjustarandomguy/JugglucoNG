@file:JvmName("QuickLogButtons")

package tk.glucodata

import android.content.Context

/*
 * "Quick log buttons" (notification settings): "Log insulin" and "Log food" on the ongoing
 * glucose notification, "+ Insulin" and "+ Food" on the floating glucose's details. On unless
 * turned off, and only while the journal is on and restricted mode lets it be edited; insulin
 * only while its library is on too. Here rather than with the phone's journal code because the
 * notification (Notify, in src/main) asks too.
 */

private const val PREFS_NAME = "tk.glucodata_preferences"
private const val JOURNAL_ENABLED_KEY = "dashboard_journal_enabled"
private const val JOURNAL_INSULIN_LIBRARY_KEY = "dashboard_journal_insulin_library_enabled"
private const val QUICK_LOG_BUTTONS_KEY = "notification_quick_log_buttons"

/**
 * The extra the phone's quick entry sheet (ui.journal.JournalQuickEntryActivity) reads its entry
 * type from, a JournalEntryType storage value; the notification, which cannot see that class,
 * sets it with [QUICK_LOG_TYPE_INSULIN] or [QUICK_LOG_TYPE_FOOD].
 */
const val QUICK_ENTRY_EXTRA_TYPE = "tk.glucodata.journal.quick_entry.TYPE"

/** JournalEntryType.INSULIN's storage value. */
const val QUICK_LOG_TYPE_INSULIN = "insulin"

/** JournalEntryType.CARBS's storage value: food. */
const val QUICK_LOG_TYPE_FOOD = "carbs"

/**
 * The entry types quick log buttons are offered for, in their order: none unless the journal and
 * the setting are on and restricted mode, if on, allows journal entries; no insulin while the
 * insulin library is off, as in the journal's own add menu.
 */
internal fun quickLogTypes(
    journalEnabled: Boolean,
    buttonsEnabled: Boolean,
    canEditJournal: Boolean,
    insulinLibraryEnabled: Boolean
): List<String> = when {
    !journalEnabled || !buttonsEnabled || !canEditJournal -> emptyList()
    insulinLibraryEnabled -> listOf(QUICK_LOG_TYPE_INSULIN, QUICK_LOG_TYPE_FOOD)
    else -> listOf(QUICK_LOG_TYPE_FOOD)
}

/** [quickLogTypes] as things are set now: what the notification offers. */
fun quickLogTypes(context: Context): List<String> {
    val prefs = prefs(context)
    return quickLogTypes(
        journalEnabled = prefs.getBoolean(JOURNAL_ENABLED_KEY, true),
        buttonsEnabled = prefs.getBoolean(QUICK_LOG_BUTTONS_KEY, true),
        canEditJournal = RestrictedMode.current().canEditJournal,
        insulinLibraryEnabled = journalInsulinLibraryEnabled(context)
    )
}

/** Whether any quick log button is offered: the floating glucose's details ask this. */
fun quickLogButtonsEnabled(context: Context): Boolean = quickLogTypes(context).isNotEmpty()

/** The insulin library's switch: off, the journal offers no insulin to log. */
fun journalInsulinLibraryEnabled(context: Context): Boolean =
    prefs(context).getBoolean(JOURNAL_INSULIN_LIBRARY_KEY, true)

/** The setting alone, whatever the journal: what its switch shows. */
fun quickLogButtonsSetting(context: Context): Boolean = prefs(context).getBoolean(QUICK_LOG_BUTTONS_KEY, true)

/** Turns the setting on or off; the caller refreshes the notification. */
fun setQuickLogButtonsSetting(context: Context, enabled: Boolean) {
    prefs(context).edit().putBoolean(QUICK_LOG_BUTTONS_KEY, enabled).apply()
}

private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
