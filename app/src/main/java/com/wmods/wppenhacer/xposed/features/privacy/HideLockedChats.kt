package com.wmods.wppenhacer.xposed.features.privacy

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.hook
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.utils.HomeButton
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.ViewHookDispatcher
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.features.others.MenuHome
import com.wmods.wppenhacer.xposed.utils.Utils
import org.luckypray.dexkit.query.enums.StringMatchType
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Hides the "Locked chats" entry banner/row from the WhatsApp home screen
 * and opens Locked Chats on a double left swipe from the home page or via
 * the home 3-dot overflow menu.
 */
class HideLockedChats(classLoader: ClassLoader, preferences: SharedPreferences) :
    Feature(classLoader, preferences) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val idMatchCache = ConcurrentHashMap<Int, Boolean>()

    @Volatile
    private var enabled: Boolean = false

    @Volatile
    private var lockedActivityClass: Class<*>? = null

    @Volatile
    private var capturedLockedRowRef: WeakReference<View>? = null

    @Volatile
    private var lockedLabelLower: String? = null

    @Volatile
    private var downX: Float = 0f

    @Volatile
    private var downY: Float = 0f

    @Volatile
    private var lastLeftSwipeMs: Long = 0L

    override fun doHook() {
        enabled = xprefs.getBoolean(PREF_KEY, false)
        lockedActivityClass = resolveLockedConversationsActivity()
        lockedLabelLower = resolveLockedLabel()

        // Always register so late-synced preferences take effect immediately
        MenuHome.addMenuItem(HomeButton.LOCKED_CHATS, ::insertLockedChatsMenuItem)
        hookHomeLifecycle()
        hookHideLockedBanner()
        hookDoubleLeftSwipe()
        log("HideLockedChats initialized (enabled=$enabled, label=$lockedLabelLower)")
    }

    override fun getPluginName(): String = "Hide Locked Chats"

    private fun refreshEnabled(): Boolean {
        val current = xprefs.getBoolean(PREF_KEY, false)
        enabled = current
        return current
    }

    private fun insertLockedChatsMenuItem(menu: Menu, activity: Activity): MenuItem? {
        if (!refreshEnabled()) return null
        val item = menu.add(0, 0, 0, R.string.locked_chats_menu_title)
        val icon = runCatching { activity.getDrawable(R.drawable.ic_privacy) }.getOrNull()
            ?: runCatching { Utils.application.getDrawable(R.drawable.ic_privacy) }.getOrNull()
        if (icon != null) {
            item.icon = icon
        }
        item.setOnMenuItemClickListener {
            openLockedChats(activity)
            true
        }
        return item
    }

    private fun hookHomeLifecycle() {
        WppCore.addListenerActivity { activity, state ->
            if (!WppCore.homeActivityClass.isInstance(activity)) return@addListenerActivity
            if (state != WppCore.ActivityChangeState.ChangeType.STARTED &&
                state != WppCore.ActivityChangeState.ChangeType.RESUMED
            ) return@addListenerActivity

            if (!refreshEnabled()) return@addListenerActivity
            if (lockedLabelLower == null) {
                lockedLabelLower = resolveLockedLabel()
            }

            val weakActivity = WeakReference(activity)
            for (delayMs in longArrayOf(150L, 600L, 1400L)) {
                mainHandler.postDelayed({
                    val act = weakActivity.get() ?: return@postDelayed
                    if (act.isFinishing || act.isDestroyed) return@postDelayed
                    if (!enabled) return@postDelayed
                    scanAndHideLockedRow(act.window?.decorView)
                }, delayMs)
            }
        }
    }

    private fun hookHideLockedBanner() {
        ViewHookDispatcher.onAttachedToWindow(this) { view ->
            if (!enabled) return@onAttachedToWindow
            if (!isLockedChatsEntryView(view)) return@onAttachedToWindow
            capturedLockedRowRef = WeakReference(view)
            collapseView(view)
        }

        ViewHookDispatcher.onSetFlags(this) { view, flags, mask ->
            if (!enabled) return@onSetFlags flags
            if ((mask and VISIBILITY_MASK) == 0) return@onSetFlags flags
            if (!isLockedChatsEntryView(view)) return@onSetFlags flags
            capturedLockedRowRef = WeakReference(view)
            (flags and VISIBILITY_MASK.inv()) or View.GONE
        }
    }

    private fun hookDoubleLeftSwipe() {
        runCatching {
            WppCore.homeActivityClass.resolve().firstMethod {
                name = "dispatchTouchEvent"
                superclass()
                parameters(MotionEvent::class.java)
            }.hook {
                before {
                    if (!enabled) return@before
                    val event = args.getOrNull(0) as? MotionEvent ?: return@before
                    val activity = instance as? Activity ?: return@before

                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.x
                            downY = event.y
                        }
                        MotionEvent.ACTION_UP -> {
                            val diffX = event.x - downX
                            val diffY = event.y - downY
                            val density = activity.resources.displayMetrics.density
                            val minDistancePx = SWIPE_MIN_DISTANCE_DP * density

                            val isLeftSwipe =
                                diffX < -minDistancePx && abs(diffX) > abs(diffY) * SWIPE_AXIS_RATIO
                            if (!isLeftSwipe) return@before

                            val now = SystemClock.elapsedRealtime()
                            val prev = lastLeftSwipeMs
                            if (prev > 0L && now - prev <= DOUBLE_SWIPE_WINDOW_MS) {
                                lastLeftSwipeMs = 0L
                                openLockedChats(activity)
                            } else {
                                lastLeftSwipeMs = now
                            }
                        }
                    }
                }
            }
        }.onFailure { log(it) }
    }

    private fun openLockedChats(activity: Activity) {
        // First try invoking the captured native row (preserves WhatsApp's own auth/extras)
        val captured = capturedLockedRowRef?.get()
        if (captured != null) {
            val clicked = runCatching { captured.performClick() }.getOrDefault(false)
            if (clicked) return
        }

        try {
            val targetClass = lockedActivityClass ?: resolveLockedConversationsActivity()
            lockedActivityClass = targetClass
            val className = targetClass?.name ?: DEFAULT_LOCKED_ACTIVITY
            val intent = Intent().apply {
                setClassName(Utils.application.packageName, className)
            }
            activity.startActivity(intent)
        } catch (t: Throwable) {
            log(t)
            Utils.showToast("Unable to open locked chats: ${t.message}")
        }
    }

    private fun isLockedChatsEntryView(view: View): Boolean {
        val id = view.id
        if (id > 0) {
            val cached = idMatchCache[id]
            if (cached != null) return cached
            val matched = checkResourceNameMatches(view, id)
            idMatchCache[id] = matched
            if (matched) return true
        }
        return false
    }

    private fun checkResourceNameMatches(view: View, id: Int): Boolean {
        val entryName = runCatching {
            view.resources.getResourceEntryName(id).lowercase()
        }.getOrNull() ?: return false
        return entryName.contains("locked_chat") ||
            entryName.contains("chat_lock") ||
            entryName.contains("locked_folder")
    }

    private fun scanAndHideLockedRow(root: View?) {
        if (root !is ViewGroup) return
        val labels = HashSet<String>().apply {
            add("locked chats")
            lockedLabelLower?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
        walkForLockedRow(root, labels, depth = 0)
    }

    private fun walkForLockedRow(group: ViewGroup, labels: Set<String>, depth: Int) {
        if (depth > 8) return
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i) ?: continue
            if (child is ListView || child is RecyclerView) {
                scanListForLockedRow(child as ViewGroup, labels)
                continue
            }
            if (child is ViewGroup) {
                if (isLockedChatsEntryView(child)) {
                    capturedLockedRowRef = WeakReference(child)
                    collapseView(child)
                    continue
                }
                walkForLockedRow(child, labels, depth + 1)
            }
        }
    }

    private fun scanListForLockedRow(list: ViewGroup, labels: Set<String>) {
        // Locked chats banner is always near the top of the conversations list
        val limit = minOf(list.childCount, 8)
        for (i in 0 until limit) {
            val row = list.getChildAt(i) ?: continue
            if (isLockedChatsEntryView(row) || rowContainsExactLabel(row, labels, depth = 0)) {
                capturedLockedRowRef = WeakReference(row)
                collapseView(row)
            }
        }
    }

    private fun rowContainsExactLabel(view: View, labels: Set<String>, depth: Int): Boolean {
        if (depth > 4) return false
        if (view is TextView) {
            val txt = view.text?.toString()?.trim()?.lowercase() ?: return false
            return txt in labels
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (rowContainsExactLabel(view.getChildAt(i), labels, depth + 1)) return true
            }
        }
        return false
    }

    private fun collapseView(view: View) {
        if (view.visibility != View.GONE) {
            view.visibility = View.GONE
        }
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

    private fun resolveLockedLabel(): String? {
        for (name in LOCKED_STRING_NAMES) {
            val id = Utils.getID(name, "string")
            if (id > 0) {
                val text = runCatching { Utils.application.getString(id).trim().lowercase() }.getOrNull()
                if (!text.isNullOrBlank()) return text
            }
        }
        return null
    }

    private fun resolveLockedConversationsActivity(): Class<*>? {
        return runCatching {
            Unobfuscator.findFirstClassUsingName(
                classLoader,
                StringMatchType.EndsWith,
                "LockedConversationsActivity"
            )
        }.onFailure { log(it) }.getOrNull()
    }

    companion object {
        const val PREF_KEY = "hide_locked_chats"
        private const val VISIBILITY_MASK = 0x0000000C
        private const val SWIPE_MIN_DISTANCE_DP = 60f
        private const val SWIPE_AXIS_RATIO = 1.2f
        private const val DOUBLE_SWIPE_WINDOW_MS = 1500L
        private const val DEFAULT_LOCKED_ACTIVITY =
            "com.whatsapp.conversation.conversationslist.LockedConversationsActivity"

        private val LOCKED_STRING_NAMES = arrayOf(
            "locked_chats",
            "chat_lock_folder_title",
            "chat_lock_entry_point_title",
            "locked_chats_folder_title"
        )
    }
}
