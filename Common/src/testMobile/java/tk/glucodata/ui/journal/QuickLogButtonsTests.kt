package tk.glucodata.ui.journal

import org.junit.Assert.assertEquals
import org.junit.Test
import tk.glucodata.QUICK_LOG_TYPE_FOOD
import tk.glucodata.QUICK_LOG_TYPE_INSULIN
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.quickLogTypes

class QuickLogButtonsTests {
    @Test
    fun theNotificationsLogInsulinAndLogFoodOpenTheSheetOnThoseTypes() {
        // Notify (src/main) cannot see JournalEntryType: it names the two types by their
        // storage values, which the sheet's activity reads back (typeOf).
        assertEquals(JournalEntryType.INSULIN.storageValue, QUICK_LOG_TYPE_INSULIN)
        assertEquals(JournalEntryType.CARBS.storageValue, QUICK_LOG_TYPE_FOOD)
    }

    @Test
    fun insulinIsOfferedOnlyWhileItsLibraryIsOn() {
        fun offered(
            journal: Boolean = true,
            buttons: Boolean = true,
            canEdit: Boolean = true,
            insulinLibrary: Boolean = true
        ) = quickLogTypes(journal, buttons, canEdit, insulinLibrary)
        assertEquals(listOf(QUICK_LOG_TYPE_INSULIN, QUICK_LOG_TYPE_FOOD), offered())
        assertEquals(listOf(QUICK_LOG_TYPE_FOOD), offered(insulinLibrary = false))
        assertEquals(emptyList<String>(), offered(journal = false))
        assertEquals(emptyList<String>(), offered(buttons = false))
        assertEquals(emptyList<String>(), offered(canEdit = false))
    }
}
