package com.wmods.wppenhacer.xposed.features.privacy

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.utils.HomeButton
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.ViewHookDispatcher
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.features.others.MenuHome
import com.wmods.wppenhacer.xposed.utils.Utils
import org.luckypray.dexkit.query.enums.StringMatchType

/**
 * Hides the "Locked chats" entry banner/row from the WhatsApp home screen
 * and exposes a shortcut to open Locked Chats from the home 3-dot overflow menu
 * (or toolbar, configurable via Home Buttons layout).
 */
class HideLockedChats(classLoader: ClassLoader, preferences: SharedPreferences) :
    Feature(classLoader, preferences) {

    @Volatile
    private var lockedActivityClass: Class<*>? = null

    @Volatile
    private var resolvedIds: Set<Int> = emptySet()

    @Volatile
    private var resolvedBannerClasses: Set<Class<*>> = emptySet()

    override fun doHook() {
        if (!xprefs.getBoolean(PREF_KEY, false)) return

        resolvedIds = resolveLockedViewIds()
        resolvedBannerClasses = resolveLockedBannerClasses()
        lockedActivityClass = resolveLockedConversationsActivity()

        MenuHome.addMenuItem(HomeButton.LOCKED_CHATS, ::insertLockedChatsMenuItem)
        hookHideLockedBanner()
    }

    override fun getPluginName(): String = "Hide Locked Chats"

    private fun insertLockedChatsMenuItem(menu: Menu, activity: Activity): MenuItem? {
        if (!xprefs.getBoolean(PREF_KEY, false)) return null
        val item = menu.add(0, 0, 0, R.string.locked_chats_menu_title)
        val icon = Utils.application.getDrawable(R.drawable.ic_privacy)
        if (icon != null) {
            item.icon = icon
        }
        item.setOnMenuItemClickListener {
            openLockedChats(activity)
            true
        }
        return item
    }

    private fun openLockedChats(activity: Activity) {
        try {
            val targetClass = lockedActivityClass ?: resolveLockedConversationsActivity()
            lockedActivityClass = targetClass
            val className = targetClass?.name ?: DEFAULT_LOCKED_ACTIVITY
            val intent = Intent().apply {
                setClassName(Utils.application.packageName, className)
            }
            activity.startActivity(intent)
        } catch (t: Throwable) {
            logDebug(t)
            Utils.showToast(t.message ?: "Unable to open locked chats")
        }
    }

    private fun hookHideLockedBanner() {
        ViewHookDispatcher.onAttachedToWindow(this) { view ->
            if (!isLockedChatsEntryView(view)) return@onAttachedToWindow
            collapseView(view)
        }

        ViewHookDispatcher.onSetFlags(this) { view, flags, mask ->
            if ((mask and VISIBILITY_MASK) == 0) return@onSetFlags flags
            if (!isLockedChatsEntryView(view)) return@onSetFlags flags
            (flags and VISIBILITY_MASK.inv()) or View.GONE
        }
    }

    private fun isLockedChatsEntryView(view: View): Boolean {
        val id = view.id
        if (id > 0 && resolvedIds.contains(id)) return true
        val bannerClasses = resolvedBannerClasses
        if (bannerClasses.isNotEmpty() && bannerClasses.any { it.isInstance(view) }) return true
        return false
    }

    private fun collapseView(view: View) {
        view.visibility = View.GONE
        val lp = view.layoutParams ?: return
        var changed = false
        if (lp.height != 0) {
            lp.height = 0
            changed = true
        }
        if (lp is ViewGroup.MarginLayoutParams) {
            if (lp.topMargin != 0 || lp.bottomMargin != 0) {
                lp.topMargin = 0
                lp.bottomMargin = 0
                changed = true
            }
        }
        if (changed) {
            view.layoutParams = lp
        }
    }

    private fun resolveLockedViewIds(): Set<Int> {
        val ids = HashSet<Int>()
        for (name in LOCKED_VIEW_ID_NAMES) {
            val id = Utils.getID(name, "id")
            if (id > 0) ids.add(id)
        }
        return ids
    }

    private fun resolveLockedBannerClasses(): Set<Class<*>> {
        val classes = HashSet<Class<*>>()
        for (suffix in LOCKED_BANNER_CLASS_SUFFIXES) {
            runCatching {
                Unobfuscator.findFirstClassUsingName(
                    classLoader,
                    StringMatchType.EndsWith,
                    suffix
                )
            }.getOrNull()?.let { clazz ->
                if (View::class.java.isAssignableFrom(clazz)) {
                    classes.add(clazz)
                }
            }
        }
        return classes
    }

    private fun resolveLockedConversationsActivity(): Class<*>? {
        return runCatching {
            Unobfuscator.findFirstClassUsingName(
                classLoader,
                StringMatchType.EndsWith,
                "LockedConversationsActivity"
            )
        }.onFailure { logDebug(it) }.getOrNull()
    }

    companion object {
        const val PREF_KEY = "hide_locked_chats"
        private const val VISIBILITY_MASK = 0x0000000C
        private const val DEFAULT_LOCKED_ACTIVITY =
            "com.whatsapp.conversation.conversationslist.LockedConversationsActivity"

        private val LOCKED_VIEW_ID_NAMES = arrayOf(
            "locked_chats_banner",
            "locked_chats_row",
            "locked_chats_entry_point",
            "locked_folder_row",
            "locked_folder_banner",
            "locked_folder_container",
            "chat_lock_entry_point",
            "chat_lock_banner",
            "conversations_row_locked_chats",
            "conversations_row_chat_lock"
        )

        private val LOCKED_BANNER_CLASS_SUFFIXES = arrayOf(
            "LockedFolderBannerView",
            "LockedChatsBannerView",
            "ChatLockBannerView"
        )
    }
}
