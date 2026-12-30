package com.wmods.wppenhacer.xposed.features.privacy

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewStub
import android.view.ViewTreeObserver
import android.widget.ListView
import android.widget.TextView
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
import java.util.ArrayDeque
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Hides the "Locked chats" entry banner/row from the WhatsApp home screen
 * and opens Locked Chats on a double left swipe from the home page or via
 * the home 3-dot overflow menu.
 *
 * Verified against official WhatsApp 2.27.1.71:
 * - Entry stub ID: `conversations_swipe_to_reveal_locked_chats_stub` (`0x7f0b1206`)
 * - Container class: FrameLayout exposing `setOnLockedChatsInflateListener(Runnable)`
 * - Target activity: `com.whatsapp.conversation.conversationslist.LockedConversationsActivity`
 */
class HideLockedChats(classLoader: ClassLoader, preferences: SharedPreferences) :
    Feature(classLoader, preferences) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val idMatchCache = ConcurrentHashMap<Int, Boolean>()
    private val hiddenViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val observedActivities = Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

    @Volatile
    private var enabled: Boolean = false

    @Volatile
    private var lockedStubId: Int = 0

    @Volatile
    private var lockedActivityClass: Class<*>? = null

    @Volatile
    private var capturedLockedRowRef: WeakReference<View>? = null

    @Volatile
    private var lockedLabelLower: String? = null

    @Volatile
    private var lastScanMs: Long = 0L

    @Volatile
    private var downRawX: Float = 0f

    @Volatile
    private var downRawY: Float = 0f

    @Volatile
    private var downTimestamp: Long = 0L

    @Volatile
    private var lastRightSwipeMs: Long = 0L

    @Volatile
    private var lastGestureConsumedSwipe: Boolean = false

    @Volatile
    private var lastProcessedEventTime: Long = -1L

    @Volatile
    private var lastProcessedAction: Int = -1

    @Volatile
    private var authResultHooked: Boolean = false

    private var deferredSetFlags: ViewHookDispatcher.DeferredSetFlags? = null

    override fun doHook() {
        enabled = xprefs.getBoolean(PREF_KEY, false)
        lockedStubId = Utils.getID(LOCKED_CHATS_STUB_NAME, "id")
        lockedActivityClass = resolveLockedConversationsActivity()
        lockedLabelLower = resolveLockedLabel()

        // Always register so late-synced preferences take effect immediately
        MenuHome.addMenuItem(HomeButton.LOCKED_CHATS, ::insertLockedChatsMenuItem)
        hookViewStubInflate()
        hookLockedChatsContainer()
        hookHomeLifecycle()
        hookListViewHeaders()
        hookHideLockedBanner()
        hookDoubleLeftSwipe()
        if (enabled) deferredSetFlags?.activate()
        log("HideLockedChats initialized (enabled=$enabled, stubId=0x${lockedStubId.toString(16)}, label=$lockedLabelLower)")
    }

    /**
     * Exact hook verified from official WhatsApp 2.27.1.71 DEX:
     * `X.1mU` inflates `conversations_swipe_to_reveal_locked_chats_stub` (`0x7f0b1206`)
     * to create the `[lock icon] Locked chats` row. Intercepting inflate() captures
     * the exact row View immediately without touching Archived chats or other headers.
     */
    private fun hookViewStubInflate() {
        runCatching {
            ViewStub::class.java.resolve().firstMethod {
                name = "inflate"
                emptyParameters()
            }.hook {
                after {
                    if (!enabled) return@after
                    val stub = instance as? ViewStub ?: return@after
                    val expectedId = if (lockedStubId > 0) lockedStubId else {
                        Utils.getID(LOCKED_CHATS_STUB_NAME, "id").also { lockedStubId = it }
                    }
                    if (expectedId <= 0 || stub.id != expectedId) return@after
                    val inflated = result as? View ?: return@after
                    markAndCollapse(inflated)
                    log("Intercepted & hid conversations_swipe_to_reveal_locked_chats_stub -> ${inflated.javaClass.name}")
                }
            }
        }.onFailure { log(it) }
    }

    private fun hookLockedChatsContainer() {
        val containerClass = Unobfuscator.loadLockedChatsContainerClass(classLoader) ?: return
        runCatching {
            containerClass.resolve().firstMethod {
                name = "setOnLockedChatsInflateListener"
                parameters(Runnable::class.java)
            }.hook {
                after {
                    if (!enabled) return@after
                    val container = instance as? View ?: return@after
                    val expectedId = if (lockedStubId > 0) lockedStubId else {
                        Utils.getID(LOCKED_CHATS_STUB_NAME, "id").also { lockedStubId = it }
                    }
                    if (expectedId > 0) {
                        val stub = container.findViewById<View>(expectedId)
                        if (stub != null && stub !is ViewStub) {
                            markAndCollapse(stub)
                            log("Hid already-inflated locked chats stub view in ${containerClass.name}")
                        }
                    }
                }
            }
        }.onFailure { log(it) }
    }

    override fun getPluginName(): String = "Hide Locked Chats"

    private fun refreshEnabled(): Boolean {
        val current = xprefs.getBoolean(PREF_KEY, false)
        enabled = current
        if (current) deferredSetFlags?.activate()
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

            attachGlobalLayoutObserver(activity)

            val weakActivity = WeakReference(activity)
            for (delayMs in longArrayOf(100L, 400L, 900L, 1800L)) {
                mainHandler.postDelayed({
                    val act = weakActivity.get() ?: return@postDelayed
                    if (act.isFinishing || act.isDestroyed) return@postDelayed
                    if (!enabled) return@postDelayed
                    scanAndHideLockedRow(act)
                }, delayMs)
            }
        }
    }

    private fun attachGlobalLayoutObserver(activity: Activity) {
        val alreadyAttached = synchronized(observedActivities) {
            !observedActivities.add(activity)
        }
        if (alreadyAttached) return

        val decor = activity.window?.decorView ?: return
        val weakActivity = WeakReference(activity)
        decor.viewTreeObserver.addOnGlobalLayoutListener(
            ViewTreeObserver.OnGlobalLayoutListener {
                if (!enabled) return@OnGlobalLayoutListener
                val now = SystemClock.elapsedRealtime()
                if (now - lastScanMs < LAYOUT_SCAN_THROTTLE_MS) return@OnGlobalLayoutListener
                lastScanMs = now
                val act = weakActivity.get() ?: return@OnGlobalLayoutListener
                if (act.isFinishing || act.isDestroyed) return@OnGlobalLayoutListener
                scanAndHideLockedRow(act)
            }
        )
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
                    if (isLockedChatsEntryView(header) || containsLockedLabel(header, labels)) {
                        markAndCollapse(header)
                        log("Captured & hid ListView header: ${header.javaClass.name}")
                    }
                }
            }
        }.onFailure { log(it) }
    }

    private fun hookHideLockedBanner() {
        ViewHookDispatcher.onAttachedToWindow(this) { view ->
            if (!enabled) return@onAttachedToWindow
            if (isMarkedHidden(view) || isLockedChatsEntryView(view)) {
                markAndCollapse(view)
            }
        }

        deferredSetFlags = ViewHookDispatcher.deferSetFlags(this) { view, flags, mask ->
            if (!enabled) return@deferSetFlags flags
            if ((mask and VISIBILITY_MASK) == 0) return@deferSetFlags flags
            if (isMarkedHidden(view) || isLockedChatsEntryView(view)) {
                return@deferSetFlags (flags and VISIBILITY_MASK.inv()) or View.GONE
            }
            flags
        }
    }

    @Volatile
    private var hasHiddenViews: Boolean = false

    private fun isMarkedHidden(view: View): Boolean {
        if (!hasHiddenViews) return false
        return synchronized(hiddenViews) { hiddenViews.contains(view) }
    }

    /**
     * Hooks both framework Activity.dispatchTouchEvent and HomeActivity's own override
     * (if declared) so nothing can bypass swipe detection. Detects left swipes during
     * ACTION_MOVE as well as ACTION_UP/ACTION_CANCEL using screen-space rawX/rawY.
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
                    handleHomeTouchEvent(activity, event)
                }
            }
        }.onFailure { log(it) }

        runCatching {
            val homeDeclared = WppCore.homeActivityClass.declaredMethods.firstOrNull {
                it.name == "dispatchTouchEvent" &&
                    it.parameterCount == 1 &&
                    it.parameterTypes[0] == MotionEvent::class.java
            }
            homeDeclared?.hook {
                before {
                    if (!enabled) return@before
                    val activity = instance as? Activity ?: return@before
                    val event = args.getOrNull(0) as? MotionEvent ?: return@before
                    handleHomeTouchEvent(activity, event)
                }
            }
        }.onFailure { log(it) }
    }

    private fun handleHomeTouchEvent(activity: Activity, event: MotionEvent) {
        val action = event.actionMasked
        val eventTime = event.eventTime
        if (eventTime == lastProcessedEventTime && action == lastProcessedAction) return
        lastProcessedEventTime = eventTime
        lastProcessedAction = action

        val now = SystemClock.elapsedRealtime()
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                downTimestamp = now
                lastGestureConsumedSwipe = false
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (lastGestureConsumedSwipe) return
                val duration = now - downTimestamp
                if (duration > MAX_SINGLE_SWIPE_MS) return

                val diffX = event.rawX - downRawX
                val diffY = event.rawY - downRawY
                val minDistancePx = SWIPE_MIN_DISTANCE_DP * activity.resources.displayMetrics.density
                if (!shouldCountAsRightSwipe(diffX, diffY, minDistancePx)) return

                lastGestureConsumedSwipe = true
                val prev = lastRightSwipeMs
                if (prev > 0L && now - prev <= DOUBLE_SWIPE_WINDOW_MS) {
                    lastRightSwipeMs = 0L
                    log("Double right swipe detected -> authenticating for Locked Chats")
                    openLockedChats(activity)
                } else {
                    lastRightSwipeMs = now
                }
            }
        }
    }

    private fun isHomeActivity(activity: Activity): Boolean {
        return activity.javaClass.simpleName == HOME_ACTIVITY_SIMPLE_NAME ||
            WppCore.homeActivityClass.isInstance(activity)
    }

    private fun openLockedChats(activity: Activity) {
        val km = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km == null || !km.isDeviceSecure) {
            launchLockedChatsActivity(activity)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val prompt = BiometricPrompt.Builder(activity)
                    .setTitle(activity.getString(R.string.locked_chats_menu_title))
                    .setSubtitle("Unlock to view locked chats")
                    .setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_STRONG or
                            BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    )
                    .build()

                prompt.authenticate(
                    CancellationSignal(),
                    activity.mainExecutor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(
                            result: BiometricPrompt.AuthenticationResult
                        ) {
                            launchLockedChatsActivity(activity)
                        }

                        override fun onAuthenticationError(
                            errorCode: Int,
                            errString: CharSequence
                        ) {
                            log("LockedChats auth error ($errorCode): $errString")
                        }
                    }
                )
                return
            } catch (t: Throwable) {
                log(t)
            }
        }

        // API 28-29 (or BiometricPrompt fallback)
        try {
            @Suppress("DEPRECATION")
            val authIntent = km.createConfirmDeviceCredentialIntent(
                activity.getString(R.string.locked_chats_menu_title),
                "Unlock to view locked chats"
            )
            if (authIntent != null) {
                hookAuthResultOnce(activity)
                activity.startActivityForResult(authIntent, REQUEST_CODE_LOCKED_AUTH)
                return
            }
        } catch (t: Throwable) {
            log(t)
        }
        Utils.showToast("Authentication required to open locked chats")
    }

    private fun hookAuthResultOnce(activity: Activity) {
        if (!authResultHooked) {
            synchronized(this) {
                if (!authResultHooked) {
                    authResultHooked = true
                    runCatching {
                        Activity::class.java.resolve().firstMethod {
                            name = "onActivityResult"
                            parameters(
                                Int::class.javaPrimitiveType!!,
                                Int::class.javaPrimitiveType!!,
                                Intent::class.java
                            )
                        }.hook {
                            before {
                                val reqCode = args.getOrNull(0) as? Int ?: return@before
                                if (reqCode != REQUEST_CODE_LOCKED_AUTH) return@before
                                val resCode = args.getOrNull(1) as? Int ?: return@before
                                val act = instance as? Activity ?: return@before
                                if (resCode == Activity.RESULT_OK) {
                                    launchLockedChatsActivity(act)
                                }
                                result = null
                            }
                        }
                    }.onFailure { log(it) }
                }
            }
        }
    }

    private fun launchLockedChatsActivity(activity: Activity) {
        try {
            val targetClass = lockedActivityClass ?: resolveLockedConversationsActivity()
            lockedActivityClass = targetClass
            val className = targetClass?.name ?: DEFAULT_LOCKED_ACTIVITY
            val intent = Intent().apply {
                setClassName(activity.packageName, className)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            activity.startActivity(intent)
            log("Opened Locked Chats via startActivity($className)")
            return
        } catch (t: Throwable) {
            log(t)
            val captured = capturedLockedRowRef?.get()
            if (captured != null) {
                val target = findClickableTarget(captured)
                val clicked = runCatching { target?.performClick() == true }.getOrDefault(false)
                if (clicked) {
                    log("Opened Locked Chats via fallback captured row click")
                    return
                }
            }
            Utils.showToast("Unable to open locked chats: ${t.message}")
        }
    }

    private fun findClickableTarget(root: View): View? {
        if (root.isClickable && root.hasOnClickListeners()) return root
        var parent = root.parent
        var up = 0
        while (parent is View && up < 3) {
            if (parent.isClickable && parent.hasOnClickListeners()) return parent
            parent = parent.parent
            up++
        }
        if (root is ViewGroup) {
            val queue = ArrayDeque<View>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < 40) {
                val cur = queue.removeFirst()
                visited++
                if (cur.isClickable && cur.hasOnClickListeners()) return cur
                if (cur is ViewGroup) {
                    for (i in 0 until cur.childCount) {
                        cur.getChildAt(i)?.let { queue.add(it) }
                    }
                }
            }
        }
        return null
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

    /**
     * Iterative BFS over the full DecorView tree (no fragile depth cap).
     * When a TextView / contentDescription matches "Locked chats" (or the
     * localized resource string), walks upward to the full-row container
     * and collapses it completely.
     */
    private fun scanAndHideLockedRow(activity: Activity) {
        val root = activity.window?.decorView ?: return
        val labels = buildLabels()
        val density = activity.resources.displayMetrics.density
        val minRowHeightPx = (ROW_MIN_HEIGHT_DP * density).toInt()
        val maxRowHeightPx = (ROW_MAX_HEIGHT_DP * density).toInt()
        val minRowWidthPx = (activity.resources.displayMetrics.widthPixels * 0.65f).toInt()

        val queue = ArrayDeque<View>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_BFS_NODES) {
            val node = queue.removeFirst()
            visited++

            if (isLockedChatsEntryView(node)) {
                markAndCollapse(node)
                continue
            }

            if (isExactLockedLabelNode(node, labels)) {
                val row = climbToRowContainer(node, minRowHeightPx, maxRowHeightPx, minRowWidthPx)
                if (!isMarkedHidden(row)) {
                    log("Hiding locked chats row: class=${row.javaClass.name}, id=${safeResName(row)}, h=${row.height}")
                }
                markAndCollapse(row)
                continue
            }

            if (node is ViewGroup) {
                for (i in 0 until node.childCount) {
                    node.getChildAt(i)?.let { queue.add(it) }
                }
            }
        }
    }

    private fun isExactLockedLabelNode(view: View, labels: Set<String>): Boolean {
        val desc = view.contentDescription?.toString()?.trim()?.lowercase()
        if (!desc.isNullOrEmpty() && isLockedLabelText(desc, labels)) {
            return true
        }
        if (view is TextView) {
            val txt = view.text?.toString()?.trim()?.lowercase() ?: return false
            return isLockedLabelText(txt, labels)
        }
        return false
    }

    private fun containsLockedLabel(root: View, labels: Set<String>): Boolean {
        val queue = ArrayDeque<View>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 40) {
            val node = queue.removeFirst()
            visited++
            if (isExactLockedLabelNode(node, labels)) return true
            if (node is ViewGroup) {
                for (i in 0 until node.childCount) {
                    node.getChildAt(i)?.let { queue.add(it) }
                }
            }
        }
        return false
    }

    private fun climbToRowContainer(
        matchNode: View,
        minRowHeightPx: Int,
        maxRowHeightPx: Int,
        minRowWidthPx: Int
    ): View {
        var best: View = matchNode
        var cur: View? = matchNode
        var steps = 0
        while (cur != null && steps < 5) {
            val h = cur.height
            val w = cur.width
            val fitsRow = w >= minRowWidthPx && h in minRowHeightPx..maxRowHeightPx
            if (fitsRow) {
                best = cur
                if (cur.isClickable && cur.hasOnClickListeners()) {
                    return cur
                }
            } else if (w >= minRowWidthPx && h > maxRowHeightPx) {
                // Reached list / page container; stop climbing
                break
            }
            cur = cur.parent as? View
            steps++
        }
        return best
    }

    private fun markAndCollapse(view: View) {
        synchronized(hiddenViews) {
            hiddenViews.add(view)
            hasHiddenViews = true
        }
        capturedLockedRowRef = WeakReference(view)
        collapseView(view)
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

    private fun safeResName(view: View): String {
        val id = view.id
        if (id <= 0) return "NO_ID"
        return runCatching { view.resources.getResourceEntryName(id) }.getOrDefault("0x${id.toString(16)}")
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
        private const val LOCKED_CHATS_STUB_NAME = "conversations_swipe_to_reveal_locked_chats_stub"
        private const val HOME_ACTIVITY_SIMPLE_NAME = "HomeActivity"
        private const val REQUEST_CODE_LOCKED_AUTH = 47292
        private const val VISIBILITY_MASK = 0x0000000C
        private const val SWIPE_MIN_DISTANCE_DP = 45f
        private const val SWIPE_AXIS_RATIO = 1.1f
        private const val MAX_SINGLE_SWIPE_MS = 900L
        private const val DOUBLE_SWIPE_WINDOW_MS = 1800L
        private const val LAYOUT_SCAN_THROTTLE_MS = 150L
        private const val ROW_MIN_HEIGHT_DP = 28
        private const val ROW_MAX_HEIGHT_DP = 110
        private const val MAX_BFS_NODES = 1200
        private const val DEFAULT_LOCKED_ACTIVITY =
            "com.whatsapp.conversation.conversationslist.LockedConversationsActivity"

        private val LOCKED_STRING_NAMES = arrayOf(
            "locked_chats",
            "chat_lock_folder_title",
            "chat_lock_entry_point_title",
            "locked_chats_folder_title"
        )

        @JvmStatic
        fun shouldCountAsRightSwipe(diffX: Float, diffY: Float, minDistancePx: Float): Boolean {
            return diffX > minDistancePx && abs(diffX) > abs(diffY) * SWIPE_AXIS_RATIO
        }

        @JvmStatic
        fun isLockedLabelText(normalizedText: String, labels: Set<String>): Boolean {
            return labels.any { label ->
                if (normalizedText == label) return@any true
                if (!normalizedText.startsWith(label)) return@any false
                val tail = normalizedText.substring(label.length).trim()
                tail.isNotEmpty() && tail.all { it.isDigit() }
            }
        }
    }
}
