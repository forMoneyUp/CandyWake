package ltd.aibit.candywake

import ltd.aibit.candywake.shortcut.Wol4Shortcuts
import org.junit.Assert.assertEquals
import org.junit.Test

class ShortcutOrderTest {
    @Test fun recentSelectionReservesBatchWithoutChangingDeviceOrder() {
        val all = "wake_selected_devices_action"
        val selected = linkedSetOf("a", "c", "b", "d")
        assertEquals(listOf("a", "c", all), Wol4Shortcuts.orderedIds(selected, emptyList(), 3))
        val history = listOf("old", "d", all, "b", "a")
        assertEquals(listOf("d", all, "b"), Wol4Shortcuts.orderedIds(selected, history, 3))
        assertEquals(listOf(all), Wol4Shortcuts.orderedIds(selected, history, 1))
        assertEquals(listOf("a", "c", "b", "d"), selected.toList())
    }
}
