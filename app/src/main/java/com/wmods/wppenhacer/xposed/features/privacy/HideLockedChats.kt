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
import com.highcapable.yukihookapi.extension.kavaref.hookAll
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
    private var downRawX: Float = 0f

    @Volatile
    private var downRawY: Float = 0f

    @Volatile
    private var downTimestamp: Long = 0L

    @Volatile
    private var lastLeftSwipeMs: Long = 0L

    override fun doHook() {
        enabled = xprefs.getBoolean(PREF_KEY, false)
        lockedActivityClass = resolveLockedConversationsActivity()
        lockedLabelLower = resolveLockedLabel()

        // Always register so late-synced preferences take effect immediately
        MenuHome.addMenuItem(HomeButton.LOCKED_CHATS, ::insertLockedChatsMenuItem)
        hookHomeLifecycle()
        hookListViewHeaders()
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
            if (!isHomeActivity(activity)) return@addListenerActivity
            if (state != WppCore.ActivityChangeState.ChangeType.STARTED &&
                state != WppCore.ActivityChangeState.ChangeType.RESUMED
            ) return@addListenerActivity

            if (!refreshEnabled()) return@addListenerActivity
            if (lockedLabelLower == null) {
                lockedLabelLower = resolveLockedLabel()
            }

            val weakActivity = WeakReference(activity)
            for (delayMs in longArrayOf(150L, 600L, 1400L, 2600L)) {
                mainHandler.postDelayed({
                    val act = weakActivity.get() ?: return@postDelayed
                    if (act.isFinishing || act.isDestroyed) return@postDelayed
                    if (!enabled) return@postDelayed
                    scanAndHideLockedRow(act.window?.decorView)
                }, delayMs)
            }
        }
    }

    private fun hookListViewHeaders() {
        runCatching {
            ListView::class.java.resolve().method {
                name = "addHeaderView"
            }.hookAll {
                before {
                    if (!enabled) return@before
                    val header = args.getOrNull(0) as? View ?: return@before
                    val labels = buildLabels()
                    if (isLockedChatsEntryView(header) || rowContainsLockedLabel(header, labels, 0)) {
                        capturedLockedRowRef = WeakReference(header)
                        collapseView(header)
                        log("Captured & hid locked chats ListView header: ${header.javaClass.name}")
                    }
                }
            }
        }.onFailure { log(it) }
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

    /**
     * Hooks framework Activity.dispatchTouchEvent directly (same pattern as
     * FeatureLoader.hookErrorDialog) so obfuscation/subclasses can never break it.
     * Uses screen-space rawX/rawY coordinates unaffected by ViewPager translation.
     */
    private fun hookDoubleLeftSwipe() {
        runCatching {
            Activity::class.java.resolve().firstMethod {
                name = "dispatchTouchEvent"
                parameters(MotionEvent::class.java)
            }.hook {
                before {
                    if (!enabled) return@before
                    val activity = instance as? Activity ?: return@before
                    if (!isHomeActivity(activity)) return@before
                    val event = args.getOrNull(0) as? MotionEvent ?: return@before

                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downRawX = event.rawX
                            downRawY = event.rawY
                            downTimestamp = SystemClock.elapsedRealtime()
                        }
                        MotionEvent.ACTION_UP -> {
                            val now = SystemClock.elapsedRealtime()
                            val gestureDuration = now - downTimestamp
                            if (gestureDuration > MAX_SINGLE_SWIPE_MS) return@before

                            val diffX = event.rawX - downRawX
                            val diffY = event.rawY - downRawY
                            val minDistancePx = SWIPE_MIN_DISTANCE_DP * activity.resources.displayMetrics.density

                            val isLeftSwipe =
                                diffX < -minDistancePx && abs(diffX) > abs(diffY) * SWIPE_AXIS_RATIO
                            if (!isLeftSwipe) return@before

                            val prev = lastLeftSwipeMs
                            if (prev > 0L && now - prev <= DOUBLE_SWIPE_WINDOW_MS) {
                                lastLeftSwipeMs = 0L
                                log("Double left swipe detected -> opening Locked Chats")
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

    private fun isHomeActivity(activity: Activity): Boolean {
        return activity.javaClass.simpleName == HOME_ACTIVITY_SIMPLE_NAME ||
            WppCore.homeActivityClass.isInstance(activity)
    }

    private fun openLockedChats(activity: Activity) {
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

    private fun buildLabels(): Set<String> {
        return HashSet<String>().apply {
            add("locked chats")
            lockedLabelLower?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
    }

    private fun scanAndHideLockedRow(root: View?) {
        if (root !is ViewGroup) return
        val labels = buildLabels()
        walkForLockedRow(root, labels, depth = 0)
    }

    private fun walkForLockedRow(group: ViewGroup, labels: Set<String>, depth: Int) {
        if (depth > 9) return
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
        val limit = minOf(list.childCount, 8)
        for (i in 0 until limit) {
            val row = list.getChildAt(i) ?: continue
            if (isLockedChatsEntryView(row) || rowContainsLockedLabel(row, labels, depth = 0)) {
                capturedLockedRowRef = WeakReference(row)
                collapseView(row)
            }
        }
    }

    private fun rowContainsLockedLabel(view: View, labels: Set<String>, depth: Int): Boolean {
        if (depth > 5) return false
        val desc = view.contentDescription?.toString()?.trim()?.lowercase()
        if (!desc.isNullOrEmpty() && labels.any { desc == it || desc.startsWith(it) }) {
            return true
        }
        if (view is TextView) {
            val txt = view.text?.toString()?.trim()?.lowercase() ?: return false
            return labels.any { txt == it || txt.startsWith(it) }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (rowContainsLockedLabel(view.getChildAt(i), labels, depth + 1)) return true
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
        private const val HOME_ACTIVITY_SIMPLE_NAME = "HomeActivity"
        private const val VISIBILITY_MASK = 0x0000000C
        private const val SWIPE_MIN_DISTANCE_DP = 55f
        private const val SWIPE_AXIS_RATIO = 1.15f
        private const val MAX_SINGLE_SWIPE_MS = 700L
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
