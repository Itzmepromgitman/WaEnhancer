package com.wmods.wppenhacer.xposed.features.general

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.content.ContextCompat
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.FeatureLoader
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp
import com.wmods.wppenhacer.xposed.features.listeners.ConversationItemListener
import com.wmods.wppenhacer.xposed.utils.Utils

/**
 * Adds a lightweight, semi-transparent pencil button on the left side of freshly sent messages
 * for instant one-tap launch into WhatsApp's native EditMessageActivity.
 *
 * Verified against WhatsApp 2.27.1.71:
 * - ConversationRow (X.K6W / BubbleRelativeLayout) extends raw android.view.ViewGroup and its
 *   onLayout ONLY positions its own known field-referenced children (main_layout, etc.).
 *   Any extra child added via row.addView() stays 0x0 unless we explicitly measure() and
 *   layout() it relative to main_layout.
 * - Launches com.whatsapp.conversation.EditMessageActivity using plain-string Intent extras
 *   verified in X.1P2.A02 (classes.dex) & classes11.dex:
 *   message_source_type="CHAT", fMessageKeyId, fMessageKeyFromMe, fMessageKeyJid.
 */
class QuickEditMessage(loader: ClassLoader, preferences: SharedPreferences) :
    Feature(loader, preferences) {

    private class EditState {
        var messageId: String = ""
        var remoteJid: String = ""
        var isFromMe: Boolean = false
        var anchor: View? = null
        var layoutListener: View.OnLayoutChangeListener? = null
    }

    @Volatile
    private var enabled: Boolean = true

    private var mainLayoutId: Int = 0
    private var messageTextId: Int = 0
    private var captionId: Int = 0
    private var iconSizePx: Int = 0
    private var iconPadPx: Int = 0
    private var sideGapPx: Int = 0
    private var bottomOffsetPx: Int = 0
    private var exactMeasureSpec: Int = 0
    private var lastLaunchElapsedMs: Long = 0L
    private var loggedTimestampWarning: Boolean = false

    private var cachedDarkMode: Boolean? = null
    private var cachedBgState: Drawable.ConstantState? = null
    private var cachedIconTint: Int = Color.WHITE

    override fun doHook() {
        enabled = xprefs.getBoolean(PREF_KEY, true)
        mainLayoutId = Utils.getID("main_layout", "id")
        messageTextId = Utils.getID("message_text", "id")
        captionId = Utils.getID("caption", "id")

        val density = Utils.application.resources.displayMetrics.density
        iconSizePx = (ICON_SIZE_DP * density + 0.5f).toInt()
        iconPadPx = (ICON_PAD_DP * density + 0.5f).toInt()
        sideGapPx = (SIDE_GAP_DP * density + 0.5f).toInt()
        bottomOffsetPx = (BOTTOM_OFFSET_DP * density + 0.5f).toInt()
        exactMeasureSpec = View.MeasureSpec.makeMeasureSpec(iconSizePx, View.MeasureSpec.EXACTLY)

        if (mainLayoutId == 0) {
            log("main_layout resource ID not found; QuickEditMessage inactive")
            return
        }

        // Keep @Volatile enabled fresh without hitting SharedPreferences on every row bind.
        WppCore.addListenerActivity { _, type ->
            if (type == WppCore.ActivityChangeState.ChangeType.STARTED ||
                type == WppCore.ActivityChangeState.ChangeType.RESUMED
            ) {
                enabled = xprefs.getBoolean(PREF_KEY, true)
            }
        }

        ConversationItemListener.addListener(object :
            ConversationItemListener.OnConversationItemListener {
            override fun onItemBind(fMessage: FMessageWpp, viewGroup: ViewGroup) {
                try {
                    bindButton(fMessage, viewGroup)
                } catch (e: Throwable) {
                    log(e)
                }
            }
        })
    }

    private fun bindButton(fMessage: FMessageWpp, row: ViewGroup) {
        val existing = row.getTag(TAG_BUTTON_KEY) as? ImageView
        if (!enabled || !isEligibleForQuickEdit(fMessage, row)) {
            if (existing != null && existing.visibility != View.GONE) {
                existing.visibility = View.GONE
            }
            return
        }

        val key = fMessage.key
        val rawJid = extractExactRawJid(key)
        if (rawJid.isEmpty() || key.messageID.isEmpty()) {
            if (existing != null && existing.visibility != View.GONE) {
                existing.visibility = View.GONE
            }
            return
        }

        val mainLayout = row.findViewById<View>(mainLayoutId) ?: run {
            if (existing != null && existing.visibility != View.GONE) {
                existing.visibility = View.GONE
            }
            return
        }

        val button = existing ?: createButton(row, mainLayout).also {
            row.setTag(TAG_BUTTON_KEY, it)
        }

        val state = button.tag as EditState
        state.messageId = key.messageID
        state.remoteJid = rawJid
        state.isFromMe = key.isFromMe

        if (state.anchor !== mainLayout) {
            state.anchor?.let { prev -> state.layoutListener?.let(prev::removeOnLayoutChangeListener) }
            state.anchor = mainLayout
            val listener = state.layoutListener ?: View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (button.visibility == View.VISIBLE) {
                    layoutNextToBubble(button, mainLayout, row)
                }
            }.also { state.layoutListener = it }
            mainLayout.addOnLayoutChangeListener(listener)
        }

        applyThemeIfNeeded(button, row.context)
        if (button.visibility != View.VISIBLE) {
            button.alpha = IDLE_ALPHA
            button.scaleX = 1f
            button.scaleY = 1f
            button.visibility = View.VISIBLE
        }
        // Always ensure explicit measure/layout because BubbleRelativeLayout (X.K6W) skips unknown children.
        button.bringToFront()
        layoutNextToBubble(button, mainLayout, row)
    }

    private fun isEligibleForQuickEdit(fMessage: FMessageWpp, row: ViewGroup): Boolean {
        val key = fMessage.key
        if (!key.isFromMe) return false

        val ts = fMessage.timeStamp
        if (ts > 0L) {
            val age = System.currentTimeMillis() - ts
            if (age < -CLOCK_SKEW_MS || age >= EDIT_WINDOW_MS) return false
        } else if (!loggedTimestampWarning) {
            loggedTimestampWarning = true
            log("fMessage.timeStamp unavailable ($ts); allowing quick edit icon on sent text rows")
        }

        // Must contain editable text or media caption.
        return (messageTextId != 0 && row.findViewById<View?>(messageTextId) != null) ||
            (captionId != 0 && row.findViewById<View?>(captionId) != null)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createButton(row: ViewGroup, mainLayout: View): ImageView {
        val ctx = row.context
        val state = EditState()
        val button = ImageView(ctx).apply {
            tag = state
            setPadding(iconPadPx, iconPadPx, iconPadPx, iconPadPx)
            scaleType = ImageView.ScaleType.FIT_CENTER
            alpha = IDLE_ALPHA
            isClickable = true
            isFocusable = false
            contentDescription = "Quick edit message"
            elevation = 4f
            val drawable = runCatching {
                ContextCompat.getDrawable(
                    FeatureLoader.moduleContext,
                    R.drawable.ic_quick_edit_pencil
                )?.mutate()
            }.onFailure {
                log("Failed to load ic_quick_edit_pencil: ${it.message}")
            }.getOrNull()
                ?: ContextCompat.getDrawable(ctx, android.R.drawable.ic_menu_edit)?.mutate()
            if (drawable != null) setImageDrawable(drawable)
        }

        // Snappy press feedback (pure RenderThread property animations, zero relayout).
        button.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    v.animate().scaleX(PRESS_SCALE).scaleY(PRESS_SCALE).alpha(ACTIVE_ALPHA)
                        .setDuration(PRESS_ANIM_MS).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    v.animate().scaleX(1f).scaleY(1f).alpha(IDLE_ALPHA)
                        .setDuration(RELEASE_ANIM_MS).start()
                }
            }
            false
        }

        button.setOnClickListener { v ->
            val now = SystemClock.elapsedRealtime()
            if (now - lastLaunchElapsedMs < LAUNCH_DEBOUNCE_MS) return@setOnClickListener
            lastLaunchElapsedMs = now
            val s = v.tag as EditState
            if (!s.isFromMe || s.messageId.isEmpty() || s.remoteJid.isEmpty()) return@setOnClickListener
            launchNativeEdit(v.context, s.messageId, s.remoteJid)
        }

        // Add directly to row (X.K6W / BubbleRelativeLayout) with explicit size.
        row.addView(button, ViewGroup.LayoutParams(iconSizePx, iconSizePx))
        button.measure(exactMeasureSpec, exactMeasureSpec)
        layoutNextToBubble(button, mainLayout, row)
        return button
    }

    private fun layoutNextToBubble(button: ImageView, mainLayout: View, row: ViewGroup) {
        if (mainLayout.width == 0 || mainLayout.height == 0) {
            mainLayout.post {
                if (button.visibility == View.VISIBLE && button.parent === row && mainLayout.width > 0) {
                    applyExactBounds(button, mainLayout, row)
                }
            }
            return
        }
        applyExactBounds(button, mainLayout, row)
    }

    private fun applyExactBounds(button: ImageView, mainLayout: View, row: ViewGroup) {
        var left = mainLayout.left
        var top = mainLayout.top
        var p = mainLayout.parent
        while (p is View && p !== row) {
            left += p.left
            top += p.top
            p = p.parent
        }

        val targetLeft = (left - iconSizePx - sideGapPx).coerceAtLeast(0)
        val targetTop = (top + mainLayout.height - iconSizePx - bottomOffsetPx).coerceAtLeast(0)

        if (button.measuredWidth != iconSizePx || button.measuredHeight != iconSizePx) {
            button.measure(exactMeasureSpec, exactMeasureSpec)
        }
        if (button.left != targetLeft ||
            button.top != targetTop ||
            button.right != targetLeft + iconSizePx ||
            button.bottom != targetTop + iconSizePx
        ) {
            button.layout(targetLeft, targetTop, targetLeft + iconSizePx, targetTop + iconSizePx)
        }
    }

    private fun applyThemeIfNeeded(button: ImageView, context: Context) {
        val isDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        if (cachedDarkMode != isDark || cachedBgState == null) {
            cachedDarkMode = isDark
            cachedIconTint = if (isDark) Color.WHITE else 0xFF111B21.toInt()
            val bgColor = if (isDark) 0x73000000 else 0x66FFFFFF
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(bgColor)
            }
            cachedBgState = bg.constantState
        }
        if (button.background == null) {
            button.background = cachedBgState?.newDrawable()
        }
        button.drawable?.setTint(cachedIconTint)
    }

    private var keyJidField: java.lang.reflect.Field? = null
    private var jidRawStringMethod: java.lang.reflect.Method? = null

    private fun extractExactRawJid(key: FMessageWpp.Key): String {
        val rawKey = key.thisObject
        if (rawKey != null) {
            try {
                val field = keyJidField ?: rawKey.javaClass.getDeclaredField("A00").apply {
                    isAccessible = true
                }.also { keyJidField = it }
                val jidObj = field.get(rawKey)
                if (jidObj != null) {
                    val method = jidRawStringMethod ?: jidObj.javaClass.getMethod("getRawString").also {
                        jidRawStringMethod = it
                    }
                    val raw = method.invoke(jidObj) as? String
                    if (!raw.isNullOrEmpty()) return raw
                }
            } catch (_: Throwable) {
                // Fall back to UserJid properties below.
            }
        }
        return key.remoteJid.userRawString
            ?: key.remoteJid.phoneRawString
            ?: key.remoteJid.toString()
    }

    private fun launchNativeEdit(context: Context, messageId: String, remoteJid: String) {
        val activity = WppCore.getCurrentActivity() ?: context
        try {
            val intent = Intent().apply {
                setClassName(context.packageName, EDIT_ACTIVITY_CLASS)
                putExtra(EXTRA_SOURCE_TYPE, SOURCE_TYPE_CHAT)
                putExtra(EXTRA_KEY_ID, messageId)
                putExtra(EXTRA_KEY_FROM_ME, true)
                putExtra(EXTRA_KEY_JID, remoteJid)
                if (activity !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (e: Throwable) {
            log("Failed to launch EditMessageActivity (jid=$remoteJid, id=$messageId): ${e.message}")
        }
    }

    override fun getPluginName(): String = "Quick Edit Message"

    companion object {
        const val PREF_KEY = "quick_edit_button"
        private const val TAG_BUTTON_KEY = 0x6409_51ED

        private const val EDIT_ACTIVITY_CLASS = "com.whatsapp.conversation.EditMessageActivity"
        private const val EXTRA_SOURCE_TYPE = "message_source_type"
        private const val SOURCE_TYPE_CHAT = "CHAT"
        private const val EXTRA_KEY_ID = "fMessageKeyId"
        private const val EXTRA_KEY_FROM_ME = "fMessageKeyFromMe"
        private const val EXTRA_KEY_JID = "fMessageKeyJid"

        // WhatsApp allows editing sent messages within 15 minutes (10s safety margin).
        private const val EDIT_WINDOW_MS = 14L * 60L * 1000L + 50L * 1000L
        private const val CLOCK_SKEW_MS = 60_000L
        private const val LAUNCH_DEBOUNCE_MS = 300L

        private const val ICON_SIZE_DP = 28f
        private const val ICON_PAD_DP = 6f
        private const val SIDE_GAP_DP = 6f
        private const val BOTTOM_OFFSET_DP = 6f

        private const val IDLE_ALPHA = 0.58f
        private const val ACTIVE_ALPHA = 0.96f
        private const val PRESS_SCALE = 0.88f
        private const val PRESS_ANIM_MS = 65L
        private const val RELEASE_ANIM_MS = 120L
    }
}
