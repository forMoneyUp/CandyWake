package ltd.aibit.candywake.shortcut

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import androidx.core.content.edit
import ltd.aibit.candywake.R
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import androidx.annotation.RequiresApi
import android.util.Log
object Wol4Shortcuts {

    private const val PREFIX = "wake_device_"

    /**
     * 「新增设备」已经改成清单里的静态快捷方式，
     * id 与 res/xml/shortcuts.xml 保持一致。
     */

    private const val WAKE_SELECTED_ID = "wake_selected_devices_action"

    private const val PREFS_NAME = "wol4_shortcuts"

    /**
     * 最近使用顺序。
     *
     * 用 "|" 分隔的 id（设备 id 或 WAKE_SELECTED_ID），
     * 最前面 = 最近一次使用。
     */
    private const val KEY_ORDER = "shortcut_order"

    /** 单设备快捷方式最多 3 条。 */
    private const val MAX_DEVICE_SHORTCUTS = 3

    /**
     * 长按菜单最多显示的总条数（含静态快捷方式）。
     *
     * 官方文档：大多数启动器最多只显示 4 条。
     * 静态快捷方式固定排在动态快捷方式前面。
     */
    private const val MAX_VISIBLE_SHORTCUTS = 4

    /** 静态「新增设备」固定占用 1 个名额。 */
    private const val STATIC_SHORTCUT_COUNT = 1

    @Volatile
    private var publishedPinnedTargets = false
    private var suppressAutoRunPending = false

    private const val WAKE_ENTRY = "ltd.aibit.candywake.shortcut.WakeShortcutEntry"
    internal fun wakeIntent(context: Context) = Intent().setClassName(context, WAKE_ENTRY)
    internal fun isWakeEntry(intent: Intent) = intent.component?.className == WAKE_ENTRY

    const val ACTION_WAKE =
        "ltd.aibit.candywake.ACTION_WAKE_SHORTCUT"
    const val ACTION_WAKE_SELECTED =
        "ltd.aibit.candywake.ACTION_WAKE_SELECTED_SHORTCUT"
    const val ACTION_ADD =
        "ltd.aibit.candywake.ACTION_ADD_SHORTCUT"

    const val EXTRA_DEVICE_ID =
        "extra_shortcut_device_id"
    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(
            PREFS_NAME,
            Context.MODE_PRIVATE
        )

    fun markWakeStarted() {
        suppressAutoRunPending = true
    }

    fun consumeWakeAutoRunSuppression(): Boolean {
        val shouldSuppress = suppressAutoRunPending
        suppressAutoRunPending = false
        return shouldSuppress
    }

    // =========================================================
    // 最近使用顺序
    // =========================================================

    private fun readOrder(context: Context): List<String> =
        prefs(context)
            .getString(KEY_ORDER, "")
            .orEmpty()
            .split("|")
            .filter { it.isNotBlank() }

    private fun writeOrder(
        context: Context,
        order: List<String>
    ) {
        prefs(context).edit {
            putString(
                KEY_ORDER,
                order.joinToString("|")
            )
        }
    }

    /**
     * 记录一个快捷方式入口被使用。
     *
     * deviceId 既可以是真实设备 id，
     * 也可以是 WAKE_SELECTED_ID（唤醒全部）。
     *
     * 单设备入口由 HomeScreen 的统一唤醒流程调用；
     * 批量入口由 MainActivity 调用。
     */
    @Synchronized
    fun recordRecent(
        context: Context,
        deviceId: String
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) {
            return
        }

        val order =
            readOrder(context).toMutableList()

        // 最近使用的挪到最前面。
        order.remove(deviceId)
        order.add(0, deviceId)

        // 最多保留 3 台设备 + 批量入口。
        writeOrder(
            context,
            order
                .distinct()
                .take(MAX_DEVICE_SHORTCUTS + 1)
        )
    }

    /** 批量入口：记录 + 立即重排。 */
    fun onWakeSelectedUsed(
        context: Context,
        devices: List<WakeConfigDataStore.DeviceRecord>,
        selectedIds: Set<String>
    ) {
        recordRecent(context, WAKE_SELECTED_ID)
        update(context, devices, selectedIds)
    }

    /** 最近用过的设备优先，其余按列表顺序补齐。批量入口也按上次使用位置排序。 */
    internal fun orderedIds(selected: Set<String>, recent: List<String>, slots: Int): List<String> {
        val shown = LinkedHashSet<String>()
        for (id in recent) {
            if (shown.size == slots - 1) break
            if (id in selected) shown.add(id)
        }
        for (id in selected) {
            if (shown.size == slots - 1) break
            shown.add(id)
        }
        val order = recent.filterTo(ArrayList(slots)) { it == WAKE_SELECTED_ID || it in shown }
        for (id in shown) if (id !in order) order.add(id)
        if (WAKE_SELECTED_ID !in order) order.add(WAKE_SELECTED_ID)
        return order
    }

    // =========================================================
    // 桌面动态 Shortcut
    // =========================================================

    /**
     * 更新桌面动态 Shortcut。
     *
     * 「新增设备」是静态快捷方式，不在这里发布。
     *
     * 动态部分按最近使用时间排序，
     * 名额不够时先牺牲最久没用的那个入口。
     */
    @Synchronized
    fun update(
        context: Context,
        devices: List<WakeConfigDataStore.DeviceRecord>,
        selectedIds: Set<String>
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) {
            return true
        }

        val manager =
            context.getSystemService(
                ShortcutManager::class.java
            ) ?: return false

        /*
         * 设备为空（DataStore 还没加载好 / 没有设备）：
         * 清掉动态快捷方式即可，
         * 静态「新增设备」仍在。
         */
        if (devices.isEmpty()) {
            return publish(manager, emptyList())
        }

        // 按 DataStore 的设备顺序保留当前选中项，批量入口预留一个名额。
        val selected = linkedMapOf<String, WakeConfigDataStore.DeviceRecord>()
        for (record in devices) {
            if (record.id in selectedIds) selected[record.id] = record
        }
        val slots = (minOf(manager.maxShortcutCountPerActivity, MAX_VISIBLE_SHORTCUTS) -
            STATIC_SHORTCUT_COUNT).coerceIn(0, MAX_DEVICE_SHORTCUTS + 1)
        val order = if (selected.isEmpty() || slots == 0) emptyList()
            else orderedIds(selected.keys, readOrder(context), slots)
        val shortcuts = order.mapIndexed { rank, id ->
            if (id == WAKE_SELECTED_ID) buildBatchShortcut(context, rank, selected.size)
            else buildDeviceShortcut(context, selected.getValue(id), rank)
        }

        if (!publishedPinnedTargets) {
            try {
                val old = manager.pinnedShortcuts.mapNotNull { pin ->
                    val intent = pin.intent ?: return@mapNotNull null
                    if (isWakeEntry(intent) || (intent.action != ACTION_WAKE && intent.action != ACTION_WAKE_SELECTED)) return@mapNotNull null
                    ShortcutInfo.Builder(context, pin.id)
                        .setIntent(Intent(intent).setClassName(context, WAKE_ENTRY)).build()
                }
                publishedPinnedTargets = old.isEmpty() || manager.updateShortcuts(old)
            } catch (_: IllegalStateException) {
                // Credential-protected shortcut storage can be unavailable until unlock.
            }
        }
        return publish(manager, shortcuts)
    }

    // =========================================================
    // Shortcut 构造
    // =========================================================

    @RequiresApi(Build.VERSION_CODES.N_MR1)
    private fun buildDeviceShortcut(
        context: Context,
        record: WakeConfigDataStore.DeviceRecord,
        rank: Int
    ): ShortcutInfo {

        val name =
            record.config.name
                .ifBlank {
                    record.config.macAddress
                }

        val intent =
            wakeIntent(context).apply {
                action = ACTION_WAKE

                putExtra(
                    EXTRA_DEVICE_ID,
                    record.id
                )

                flags =
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
            }

        return ShortcutInfo.Builder(
            context,
            PREFIX + record.id
        )
            .setShortLabel(name)
            .setLongLabel(
                context.getString(
                    R.string.shortcut_wake_label,
                    name
                )
            )
            .setIcon(
                Icon.createWithResource(
                    context,
                    R.drawable.shortcut_wake
                )
            )
            .setIntent(intent)
            .setRank(rank)
            .build()
    }

    @RequiresApi(Build.VERSION_CODES.N_MR1)
    private fun buildBatchShortcut(
        context: Context,
        rank: Int,
        selectedCount: Int
    ): ShortcutInfo {

        val intent =
            wakeIntent(context).apply {
                action = ACTION_WAKE_SELECTED

                flags =
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
            }

        return ShortcutInfo.Builder(
            context,
            WAKE_SELECTED_ID
        )
            .setShortLabel(context.resources.getQuantityString(R.plurals.batch_short_label, selectedCount, selectedCount))
            .setLongLabel(context.resources.getQuantityString(R.plurals.batch_long_label, selectedCount, selectedCount))
            .setIcon(
                Icon.createWithResource(
                    context,
                    R.drawable.shortcut_wake
                )
            )
            .setIntent(intent)
            .setRank(rank)
            .build()
    }

    @RequiresApi(Build.VERSION_CODES.N_MR1)
    private fun publish(
        manager: ShortcutManager,
        shortcuts: List<ShortcutInfo>
    ): Boolean {
        return try {
            manager.setDynamicShortcuts(shortcuts)
        } catch (e: Exception) {
            Log.w("Wol4Shortcuts", "publish failed", e)
            false
        }
    }
}
