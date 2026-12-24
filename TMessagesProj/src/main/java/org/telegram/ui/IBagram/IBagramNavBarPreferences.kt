package org.telegram.ui.IBagram

import android.app.Activity
import android.content.SharedPreferences
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.MessagesController
import org.telegram.messenger.R
import org.telegram.ui.Components.IconBackgroundColors
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Persistent configuration for iBagram's customizable bottom navigation bar.
 * Supports up to 5 active tabs (minimum 2, Chats always present) in any user-defined order
 * from 8 available tabs: News, Chats, Clips, Contacts, Calls, Saved Messages, Settings, Profile,
 * plus an option to hide tab labels for a compact icon-only dock.
 */
object IBagramNavBarPreferences {

    const val MAX_TABS = 5
    const val MIN_TABS = 2

    enum class NavTab(
        val id: String,
        @get:StringRes val titleRes: Int,
        @get:DrawableRes val iconRes: Int,
        val iconColorTop: Int,
        val iconColorBottom: Int,
        val isShortcutOnly: Boolean = false,
        val isRequired: Boolean = false,
    ) {
        NEWS("news", R.string.NewsTitle, R.drawable.msg_channel, IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom),
        CHATS("chats", R.string.MainTabsChats, R.drawable.msg_discussion, IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom, isRequired = true),
        CLIPS("clips", R.string.MainTabsClips, R.drawable.tabs_clips_24, 0xFF8E54E9.toInt(), 0xFF4776E6.toInt()),
        CONTACTS("contacts", R.string.MainTabsContacts, R.drawable.msg_contacts, IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom),
        CALLS("calls", R.string.MainTabsCalls, R.drawable.msg_calls, IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom),
        SAVED("saved", R.string.SavedMessages, R.drawable.outline_saved_24, IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom, isShortcutOnly = true),
        SETTINGS("settings", R.string.Settings, R.drawable.msg_settings, IconBackgroundColors.GRAY.top, IconBackgroundColors.GRAY.bottom),
        PROFILE("profile", R.string.MainTabsProfile, R.drawable.msg_openprofile, IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom);

        companion object {
            @JvmStatic
            fun fromId(id: String?): NavTab? = entries.firstOrNull { it.id == id }
        }
    }

    fun interface ChangeListener {
        fun onNavBarConfigChanged()
    }

    private const val PREFS_NAME = "ibagram_navbar"
    private const val KEY_CUSTOMIZED = "customized"
    private const val KEY_ACTIVE_TABS = "active_tabs"
    private const val KEY_SHOW_LABELS = "show_labels"

    private val versionCounter = AtomicInteger(0)
    private val listeners = CopyOnWriteArrayList<ChangeListener>()

    private fun getPrefs(): SharedPreferences =
        ApplicationLoader.applicationContext.getSharedPreferences(PREFS_NAME, Activity.MODE_PRIVATE)

    @JvmStatic
    fun getVersion(): Int = versionCounter.get()

    @JvmStatic
    fun isCustomized(): Boolean = getPrefs().getBoolean(KEY_CUSTOMIZED, false)

    @JvmStatic
    fun hasAnyCustomization(): Boolean = isCustomized() || !isShowLabels()

    @JvmStatic
    fun isShowLabels(): Boolean = getPrefs().getBoolean(KEY_SHOW_LABELS, true)

    @JvmStatic
    fun setShowLabels(show: Boolean) {
        if (isShowLabels() == show) return
        getPrefs().edit()
            .putBoolean(KEY_SHOW_LABELS, show)
            .apply()
        notifyChanged()
    }

    @JvmStatic
    fun addListener(listener: ChangeListener) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    @JvmStatic
    fun removeListener(listener: ChangeListener) {
        listeners.remove(listener)
    }

    @JvmStatic
    fun getDefaultTabs(account: Int): ArrayList<NavTab> {
        val mc = MessagesController.getInstance(account)
        val newsAllowed = mc.newsFeedAllowed()
        val callsShown = mc.callsTabShown()
        val list = ArrayList<NavTab>(MAX_TABS)
        if (newsAllowed) {
            list.add(NavTab.NEWS)
            list.add(NavTab.CHATS)
        } else {
            list.add(NavTab.CHATS)
            list.add(NavTab.CONTACTS)
        }
        list.add(NavTab.CLIPS)
        list.add(if (callsShown) NavTab.CALLS else NavTab.SETTINGS)
        list.add(NavTab.PROFILE)
        return list
    }

    @JvmStatic
    fun getActiveTabs(account: Int): ArrayList<NavTab> {
        val prefs = getPrefs()
        if (!prefs.getBoolean(KEY_CUSTOMIZED, false)) {
            return getDefaultTabs(account)
        }
        val raw = prefs.getString(KEY_ACTIVE_TABS, null).orEmpty()
        val parsed = ArrayList<NavTab>(MAX_TABS)
        val seen = HashSet<NavTab>()
        for (token in raw.split(',')) {
            val tab = NavTab.fromId(token.trim()) ?: continue
            if (seen.add(tab)) {
                parsed.add(tab)
                if (parsed.size >= MAX_TABS) break
            }
        }
        return sanitizeActiveTabs(parsed, account)
    }

    @JvmStatic
    fun getInactiveTabs(account: Int): ArrayList<NavTab> {
        val active = getActiveTabs(account).toHashSet()
        val result = ArrayList<NavTab>()
        for (tab in NavTab.entries) {
            if (tab !in active) {
                result.add(tab)
            }
        }
        return result
    }

    @JvmStatic
    fun setActiveTabs(account: Int, tabs: List<NavTab>) {
        val sanitized = sanitizeActiveTabs(tabs, account)
        val serialized = sanitized.joinToString(",") { it.id }
        getPrefs().edit()
            .putBoolean(KEY_CUSTOMIZED, true)
            .putString(KEY_ACTIVE_TABS, serialized)
            .apply()
        notifyChanged()
    }

    @JvmStatic
    fun resetToDefault() {
        getPrefs().edit()
            .remove(KEY_CUSTOMIZED)
            .remove(KEY_ACTIVE_TABS)
            .remove(KEY_SHOW_LABELS)
            .apply()
        notifyChanged()
    }

    private fun sanitizeActiveTabs(input: List<NavTab>, account: Int): ArrayList<NavTab> {
        val result = ArrayList<NavTab>(MAX_TABS)
        val seen = HashSet<NavTab>()
        for (tab in input) {
            if (seen.add(tab)) {
                result.add(tab)
                if (result.size >= MAX_TABS) break
            }
        }
        if (NavTab.CHATS !in seen) {
            if (result.size >= MAX_TABS) {
                result[result.lastIndex] = NavTab.CHATS
            } else {
                result.add(0, NavTab.CHATS)
            }
            seen.add(NavTab.CHATS)
        }
        if (result.size < MIN_TABS) {
            for (fallback in getDefaultTabs(account)) {
                if (seen.add(fallback)) {
                    result.add(fallback)
                    if (result.size >= MIN_TABS) break
                }
            }
        }
        return result
    }

    private fun notifyChanged() {
        versionCounter.incrementAndGet()
        AndroidUtilities.runOnUIThread {
            for (listener in listeners) {
                listener.onNavBarConfigChanged()
            }
        }
    }
}
