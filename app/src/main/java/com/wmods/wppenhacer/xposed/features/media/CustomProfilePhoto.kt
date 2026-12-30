package com.wmods.wppenhacer.xposed.features.media

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.hook
import com.wmods.wppenhacer.R
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.components.AlertDialogWpp
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp
import com.wmods.wppenhacer.xposed.core.components.WaContactWpp
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.features.listeners.ContactItemListener
import com.wmods.wppenhacer.xposed.utils.DesignUtils
import com.wmods.wppenhacer.xposed.utils.ReflectionUtils
import com.wmods.wppenhacer.xposed.utils.Utils
import org.luckypray.dexkit.query.enums.StringMatchType
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

/**
 * Lets the user assign a custom local profile photo to any contact or group.
 * When a contact's profile screen (ContactInfoActivity / GroupChatInfoActivity)
 * is opened, both the custom "Set photo" and the contact's "Real photo" are
 * displayed side by side inside a card AND accessible via the 3-dot menu.
 */
class CustomProfilePhoto(classLoader: ClassLoader, preferences: SharedPreferences) :
    Feature(classLoader, preferences) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingJidByActivity = WeakHashMap<Activity, String>()
    private val boundKeyByCard = WeakHashMap<LinearLayout, String>()
    private val customPhotoIndex = ConcurrentHashMap<String, File>()
    private val customPhotoVersion = ConcurrentHashMap<String, Long>()
    private val inFlightDecodes = ConcurrentHashMap.newKeySet<String>()

    // 12 MB byte-sized cache (~50-80 circular 256px avatars). Entries are only
    // evicted/replaced when that specific contact's photo is edited/removed or
    // when the cache hits its standard byte limit.
    private val avatarBitmapCache = object : LruCache<String, Bitmap>(AVATAR_CACHE_MAX_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    @Volatile
    private var contactPhotoId: Int = 0

    @Volatile
    private var enabled: Boolean = false

    @Volatile
    private var getProfilePhotoMethod: Method? = null

    override fun doHook() {
        enabled = xprefs.getBoolean(PREF_KEY, false)
        contactPhotoId = Utils.getID("contact_photo", "id")
        preloadCustomPhotoIndex()
        hookProfilePhotoStream()
        installContactListHook()
        installInfoCard(".ContactInfoActivity", "jid.UserJid")
        installInfoCard(".GroupChatInfoActivity", "jid.GroupJid")
        log("CustomProfilePhoto initialized (enabled=$enabled, cachedPhotos=${customPhotoIndex.size}, contactPhotoId=$contactPhotoId)")
    }

    private fun installContactListHook() {
        ContactItemListener.contactListeners.add(object : ContactItemListener.OnContactItemListener() {
            override fun onBind(waContact: WaContactWpp?, view: View?) {
                if (!enabled || waContact == null || view == null) return
                if (customPhotoIndex.isEmpty()) return

                val jidKey = runCatching {
                    val userJid = waContact.userJid
                    userJid.phoneRawString ?: userJid.userRawString
                }.getOrNull() ?: return

                val photoId = if (contactPhotoId > 0) contactPhotoId else {
                    Utils.getID("contact_photo", "id").also { contactPhotoId = it }
                }
                if (photoId <= 0) return
                val imageView = view.findViewById<ImageView>(photoId) ?: return

                val safeKey = sanitizeKey(jidKey)
                val customFile = customPhotoIndex[safeKey]
                if (customFile == null) {
                    if (imageView.tag != null) imageView.tag = null
                    return
                }

                // Pure in-memory version lookup (no disk stat() syscall during scroll/resume).
                val version = customPhotoVersion[safeKey] ?: 0L
                val bindTag = "$safeKey@$version"
                val cached = avatarBitmapCache.get(safeKey)
                if (cached != null && !cached.isRecycled) {
                    // Avoid redundant setImageBitmap / flicker when returning from Locked Chats.
                    if (imageView.tag == bindTag &&
                        (imageView.drawable as? BitmapDrawable)?.bitmap === cached
                    ) {
                        return
                    }
                    imageView.tag = bindTag
                    imageView.setImageBitmap(cached)
                    return
                }

                // Decode & cache off the UI thread once, then apply if still bound to this view.
                val weakIv = WeakReference(imageView)
                imageView.tag = bindTag
                if (!inFlightDecodes.add(bindTag)) return
                Utils.executor.execute {
                    try {
                        val sampled = decodeSampledFromFile(customFile, THUMB_PX) ?: return@execute
                        val circular = makeCircularBitmap(sampled)
                        if (circular !== sampled) sampled.recycle()
                        // Only store if this photo version wasn't replaced/removed while decoding.
                        if ((customPhotoVersion[safeKey] ?: -1L) == version) {
                            avatarBitmapCache.put(safeKey, circular)
                            mainHandler.post {
                                val iv = weakIv.get() ?: return@post
                                if (iv.tag == bindTag && !circular.isRecycled) {
                                    iv.setImageBitmap(circular)
                                }
                            }
                        } else {
                            circular.recycle()
                        }
                    } finally {
                        inFlightDecodes.remove(bindTag)
                    }
                }
            }
        })
    }

    override fun getPluginName(): String = "Custom Profile Photo"

    private fun refreshEnabled(): Boolean {
        val current = xprefs.getBoolean(PREF_KEY, false)
        enabled = current
        return current
    }

    private fun preloadCustomPhotoIndex() {
        val dir = runCatching { getPhotoDir() }.getOrNull() ?: return
        val files = dir.listFiles() ?: return
        for (file in files) {
            if (file.isFile && file.name.endsWith(".jpg") && file.length() > 0L) {
                val key = file.name.removeSuffix(".jpg")
                customPhotoIndex[key] = file
                customPhotoVersion[key] = file.lastModified()
            }
        }
    }

    private fun hookProfilePhotoStream() {
        runCatching {
            val method = Unobfuscator.loadGetProfilePhotoMethod(classLoader)
            getProfilePhotoMethod = method
            method.hook {
                before {
                    if (!enabled) return@before
                    if (customPhotoIndex.isEmpty()) return@before
                    if (bypassCustomPhoto.get() == true) return@before
                    val contactObj = args.firstOrNull { it != null && WaContactWpp.TYPE.isInstance(it) }
                        ?: return@before
                    val jidKey = runCatching {
                        val userJid = WaContactWpp(contactObj).userJid
                        userJid.phoneRawString ?: userJid.userRawString
                    }.getOrNull() ?: return@before

                    val customFile = customPhotoIndex[sanitizeKey(jidKey)] ?: return@before
                    result = FileInputStream(customFile)
                }
            }
        }.onFailure { log(it) }
    }

    private fun installInfoCard(activitySuffix: String, jidSuffix: String) {
        val activityClass = runCatching {
            Unobfuscator.findFirstClassUsingName(
                classLoader,
                StringMatchType.EndsWith,
                activitySuffix
            )
        }.onFailure { log(it) }.getOrNull() ?: return

        val jidMethod = runCatching {
            val jidClass = Unobfuscator.findFirstClassUsingName(
                classLoader,
                StringMatchType.EndsWith,
                jidSuffix
            )
            ReflectionUtils.findMethodUsingFilter(activityClass) {
                it.parameterCount == 0 && jidClass.isAssignableFrom(it.returnType)
            }
        }.onFailure { log(it) }.getOrNull()

        hookActivityResult(activityClass)
        hookOptionsMenu(activityClass, jidMethod)

        WppCore.addListenerActivity { activity, state ->
            if (!activityClass.isInstance(activity)) return@addListenerActivity
            if (state != WppCore.ActivityChangeState.ChangeType.STARTED &&
                state != WppCore.ActivityChangeState.ChangeType.RESUMED
            ) return@addListenerActivity

            if (!refreshEnabled()) return@addListenerActivity

            val weakActivity = WeakReference(activity)
            fun attach(attempt: Int) {
                val current = weakActivity.get() ?: return
                if (current.isFinishing || current.isDestroyed) return
                val decor = current.window?.decorView as? ViewGroup ?: return

                val rawJidObj = runCatching {
                    jidMethod?.let { ReflectionUtils.callMethod(it, current) }
                }.getOrNull()
                val jidKey = extractJidKey(rawJidObj, current)
                if (jidKey.isNullOrBlank()) {
                    if (attempt < 6) {
                        mainHandler.postDelayed({ attach(attempt + 1) }, 220L)
                    }
                    return
                }

                val existing = decor.findViewWithTag<LinearLayout>(CARD_TAG)
                if (existing != null) {
                    val safeKey = sanitizeKey(jidKey)
                    val stamp = customPhotoVersion[safeKey] ?: 0L
                    val boundKey = "$safeKey:$stamp"
                    if (synchronized(boundKeyByCard) { boundKeyByCard[existing] } != boundKey) {
                        bindCard(current, existing, rawJidObj, jidKey)
                    }
                    return
                }

                val host = findCardHost(current, decor)
                if (host == null) {
                    if (attempt < 10) {
                        mainHandler.postDelayed({ attach(attempt + 1) }, 220L)
                    }
                    return
                }

                if (host.visibility != View.VISIBLE) {
                    host.visibility = View.VISIBLE
                }

                val card = createCard(current)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    val side = dp(current, 12)
                    val vert = dp(current, 8)
                    setMargins(side, vert, side, vert)
                }
                host.addView(card, 0, lp)
                bindCard(current, card, rawJidObj, jidKey)
            }

            attach(0)
        }
    }

    private fun findCardHost(activity: Activity, decor: ViewGroup): ViewGroup? {
        for (name in CARD_HOST_IDS) {
            val id = Utils.getID(name, "id")
            if (id > 0) {
                val view = activity.window?.findViewById<ViewGroup>(id)
                if (view != null) return view
            }
        }
        return findFirstScrollableLinearLayout(decor, depth = 0)
    }

    private fun findFirstScrollableLinearLayout(group: ViewGroup, depth: Int): LinearLayout? {
        if (depth > 8) return null
        if (group is ScrollView || group is NestedScrollView) {
            val child = group.getChildAt(0)
            if (child is LinearLayout && child.orientation == LinearLayout.VERTICAL) {
                return child
            }
        }
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is ViewGroup) {
                findFirstScrollableLinearLayout(child, depth + 1)?.let { return it }
            }
        }
        return null
    }

    private fun hookOptionsMenu(activityClass: Class<*>, jidMethod: Method?) {
        runCatching {
            activityClass.resolve().firstMethod {
                name = "onCreateOptionsMenu"
                superclass()
                parameters(Menu::class.java)
            }.hook {
                after {
                    if (!refreshEnabled()) return@after
                    val menu = args.getOrNull(0) as? Menu ?: return@after
                    val activity = instance as? Activity ?: return@after
                    val item = menu.add(0, 0, 0, R.string.custom_profile_photo)
                    val icon = runCatching { activity.getDrawable(R.drawable.ic_privacy) }.getOrNull()
                    if (icon != null) item.icon = icon
                    item.setOnMenuItemClickListener {
                        val rawJidObj = runCatching {
                            jidMethod?.let { ReflectionUtils.callMethod(it, activity) }
                        }.getOrNull()
                        val jidKey = extractJidKey(rawJidObj, activity)
                        if (jidKey.isNullOrBlank()) {
                            Utils.showToast("Could not determine contact JID")
                        } else {
                            showEditorDialog(activity, rawJidObj, jidKey)
                        }
                        true
                    }
                }
            }
        }.onFailure { log(it) }
    }

    private fun showEditorDialog(activity: Activity, rawJidObj: Any?, jidKey: String) {
        val card = createCard(activity)
        bindCard(activity, card, rawJidObj, jidKey)
        AlertDialogWpp(activity)
            .setView(card)
            .setPositiveButton("Close") { dialog, _ -> dialog?.dismiss() }
            .show()
    }

    private fun hookActivityResult(activityClass: Class<*>) {
        runCatching {
            activityClass.resolve().firstMethod {
                name = "onActivityResult"
                superclass()
                parameters(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Intent::class.java)
            }.hook {
                before {
                    val reqCode = args.getOrNull(0) as? Int ?: return@before
                    if (reqCode != REQUEST_CODE_PICK_PFP) return@before
                    val resCode = args.getOrNull(1) as? Int ?: return@before
                    val data = args.getOrNull(2) as? Intent
                    val activity = instance as? Activity ?: return@before
                    val jidKey = synchronized(pendingJidByActivity) {
                        pendingJidByActivity.remove(activity)
                    } ?: return@before

                    if (resCode == Activity.RESULT_OK && data?.data != null) {
                        savePickedPhoto(activity, data.data!!, jidKey)
                    }
                    result = null
                }
            }
        }.onFailure { log(it) }
    }

    private fun savePickedPhoto(activity: Activity, uri: Uri, jidKey: String) {
        Utils.executor.execute {
            try {
                val decoded = decodeSampledFromUri(activity, uri, MAX_PHOTO_PX)
                    ?: throw IllegalStateException("Could not read selected image")

                val cropped = centerCropSquare(decoded, MAX_PHOTO_PX)
                val safeKey = sanitizeKey(jidKey)
                val targetFile = File(getPhotoDir(), "$safeKey.jpg")
                targetFile.parentFile?.mkdirs()
                FileOutputStream(targetFile).use { out ->
                    cropped.compress(Bitmap.CompressFormat.JPEG, 90, out)
                }
                val thumb = Bitmap.createScaledBitmap(cropped, THUMB_PX, THUMB_PX, true)
                val circularThumb = makeCircularBitmap(thumb)
                if (circularThumb !== thumb) thumb.recycle()
                if (cropped !== decoded) decoded.recycle()
                cropped.recycle()

                customPhotoIndex[safeKey] = targetFile
                customPhotoVersion[safeKey] = targetFile.lastModified()
                avatarBitmapCache.put(safeKey, circularThumb)

                mainHandler.post {
                    Utils.showToast("Custom photo set! Reopen chat to refresh everywhere.")
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        activity.recreate()
                    }
                }
            } catch (t: Throwable) {
                log(t)
                mainHandler.post {
                    Utils.showToast("Failed to save photo: ${t.message}")
                }
            }
        }
    }

    private fun createCard(activity: Activity): LinearLayout {
        val isDark = DesignUtils.isNightMode()
        val cardBg = if (isDark) Color.parseColor("#1F2C34") else Color.parseColor("#FFFFFF")
        val strokeColor = if (isDark) Color.parseColor("#2E3D46") else Color.parseColor("#E3E7EA")

        return LinearLayout(activity).apply {
            tag = CARD_TAG
            orientation = LinearLayout.VERTICAL
            val padH = dp(activity, 16)
            val padV = dp(activity, 14)
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(activity, 16).toFloat()
                setColor(cardBg)
                setStroke(dp(activity, 1), strokeColor)
            }
            elevation = dp(activity, 1).toFloat()
        }
    }

    private fun bindCard(
        activity: Activity,
        card: LinearLayout,
        rawJidObj: Any?,
        jidKey: String
    ) {
        val isDark = DesignUtils.isNightMode()
        val primaryText = if (isDark) Color.parseColor("#E9EDEF") else Color.parseColor("#111B21")
        val secondaryText = if (isDark) Color.parseColor("#8696A0") else Color.parseColor("#667781")
        val accent = Color.parseColor("#00A884")
        val dangerBg = if (isDark) Color.parseColor("#3A2426") else Color.parseColor("#FDECEC")
        val dangerText = if (isDark) Color.parseColor("#F17878") else Color.parseColor("#C62828")
        val safeKey = sanitizeKey(jidKey)
        val customFile = customPhotoIndex[safeKey]
        val hasCustom = customFile != null && customFile.exists() && customFile.length() > 0L

        synchronized(boundKeyByCard) {
            boundKeyByCard[card] = "$safeKey:${if (hasCustom) customFile!!.lastModified() else 0L}"
        }

        card.removeAllViews()

        val title = TextView(activity).apply {
            text = "Custom Profile Photo"
            setTextColor(primaryText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        card.addView(title)

        val subtitle = TextView(activity).apply {
            text = if (hasCustom) {
                "Showing both your set photo and the real photo"
            } else {
                "Set a custom photo for this contact on your device"
            }
            setTextColor(secondaryText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(activity, 2), 0, dp(activity, 12))
        }
        card.addView(subtitle)

        if (hasCustom) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(activity, 2), 0, dp(activity, 14))
            }

            val setCol = buildAvatarColumn(
                activity = activity,
                label = "Set photo",
                labelColor = accent,
                ringColor = accent,
                isDark = isDark
            )
            val realCol = buildAvatarColumn(
                activity = activity,
                label = "Real photo",
                labelColor = secondaryText,
                ringColor = if (isDark) Color.parseColor("#3B4A54") else Color.parseColor("#CBD3D8"),
                isDark = isDark
            )

            val colLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            row.addView(setCol.container, colLp)
            row.addView(realCol.container, colLp)
            card.addView(row)

            val fileRef = customFile!!
            val weakActivity = WeakReference(activity)
            Utils.executor.execute {
                val customThumb = decodeSampledFromFile(fileRef, THUMB_PX)
                val realThumb = loadRealPhotoBitmap(rawJidObj, fullImage = false)
                mainHandler.post {
                    val act = weakActivity.get() ?: return@post
                    if (act.isFinishing || act.isDestroyed) return@post
                    if (customThumb != null) {
                        val circular = makeCircularBitmap(customThumb)
                        if (circular !== customThumb) customThumb.recycle()
                        setCol.imageView.setImageBitmap(circular)
                        setCol.imageView.setOnClickListener {
                            showPreviewFromLoader(act, "Set photo") {
                                decodeSampledFromFile(fileRef, MAX_PHOTO_PX)
                            }
                        }
                    }
                    if (realThumb != null) {
                        val circular = makeCircularBitmap(realThumb)
                        if (circular !== realThumb) realThumb.recycle()
                        realCol.imageView.setImageBitmap(circular)
                        realCol.imageView.setOnClickListener {
                            showPreviewFromLoader(act, "Real photo") {
                                loadRealPhotoBitmap(rawJidObj, fullImage = true)
                            }
                        }
                    } else {
                        realCol.placeholderText.text = "No photo"
                        realCol.placeholderText.visibility = View.VISIBLE
                    }
                }
            }
        }

        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val setBtn = TextView(activity).apply {
            text = if (hasCustom) "Change photo" else "Set photo"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(activity, 16), dp(activity, 9), dp(activity, 16), dp(activity, 9))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(activity, 20).toFloat()
                setColor(accent)
            }
            setOnClickListener { launchPicker(activity, jidKey) }
        }
        actions.addView(setBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        if (hasCustom) {
            val resetBtn = TextView(activity).apply {
                text = "Reset"
                gravity = Gravity.CENTER
                setTextColor(dangerText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(dp(activity, 16), dp(activity, 9), dp(activity, 16), dp(activity, 9))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(activity, 20).toFloat()
                    setColor(dangerBg)
                }
                setOnClickListener {
                    customPhotoIndex.remove(safeKey)?.let { runCatching { it.delete() } }
                    customPhotoVersion.remove(safeKey)
                    avatarBitmapCache.remove(safeKey)
                    Utils.showToast("Custom profile photo removed")
                    bindCard(activity, card, rawJidObj, jidKey)
                }
            }
            val resetLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(activity, 10)
            }
            actions.addView(resetBtn, resetLp)
        }

        card.addView(actions)
    }

    private data class AvatarColumnViews(
        val container: LinearLayout,
        val imageView: ImageView,
        val placeholderText: TextView
    )

    private fun buildAvatarColumn(
        activity: Activity,
        label: String,
        labelColor: Int,
        ringColor: Int,
        isDark: Boolean
    ): AvatarColumnViews {
        val sizePx = dp(activity, 78)
        val innerPad = dp(activity, 3)

        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val frame = android.widget.FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (isDark) Color.parseColor("#2A3942") else Color.parseColor("#F0F2F5"))
                setStroke(dp(activity, 2), ringColor)
            }
            setPadding(innerPad, innerPad, innerPad, innerPad)
        }

        val iv = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        frame.addView(
            iv,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val placeholder = TextView(activity).apply {
            gravity = Gravity.CENTER
            textSize = 11f
            setTextColor(if (isDark) Color.parseColor("#8696A0") else Color.parseColor("#667781"))
            visibility = View.GONE
        }
        frame.addView(
            placeholder,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        col.addView(frame, LinearLayout.LayoutParams(sizePx, sizePx))

        val tv = TextView(activity).apply {
            text = label
            setTextColor(labelColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(0, dp(activity, 6), 0, 0)
        }
        col.addView(tv)

        return AvatarColumnViews(col, iv, placeholder)
    }

    private fun showPreviewFromLoader(
        activity: Activity,
        title: String,
        loader: () -> Bitmap?
    ) {
        val weakActivity = WeakReference(activity)
        Utils.executor.execute {
            val bitmap = runCatching(loader).getOrNull() ?: return@execute
            mainHandler.post {
                val act = weakActivity.get() ?: return@post
                if (act.isFinishing || act.isDestroyed) return@post
                val iv = ImageView(act).apply {
                    setImageBitmap(bitmap)
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    val pad = dp(act, 12)
                    setPadding(pad, pad, pad, pad)
                }
                AlertDialogWpp(act)
                    .setTitle(title)
                    .setView(iv)
                    .setPositiveButton("Close") { dialog, _ -> dialog?.dismiss() }
                    .show()
            }
        }
    }

    private fun launchPicker(activity: Activity, jidKey: String) {
        runCatching {
            synchronized(pendingJidByActivity) {
                pendingJidByActivity[activity] = jidKey
            }
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            activity.startActivityForResult(
                Intent.createChooser(intent, "Select Profile Photo"),
                REQUEST_CODE_PICK_PFP
            )
        }.onFailure {
            log(it)
            Utils.showToast("Unable to open image picker: ${it.message}")
        }
    }

    private fun loadRealPhotoBitmap(rawJidObj: Any?, fullImage: Boolean): Bitmap? {
        if (rawJidObj == null) return null
        return try {
            bypassCustomPhoto.set(true)
            val userJid = FMessageWpp.UserJid(rawJidObj)
            val waContact = WaContactWpp.getWaContactFromJid(userJid) ?: return null
            val stream: InputStream = waContact.getProfilePhoto(fullImage)
                ?: waContact.getProfilePhoto(!fullImage)
                ?: return null
            stream.use { BitmapFactory.decodeStream(it) }
        } catch (t: Throwable) {
            logDebug(t)
            null
        } finally {
            bypassCustomPhoto.remove()
        }
    }

    private fun decodeSampledFromUri(activity: Activity, uri: Uri, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        activity.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        val sampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return activity.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        }
    }

    private fun decodeSampledFromFile(file: File, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val sampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
    }

    private fun calculateInSampleSize(width: Int, height: Int, maxDim: Int): Int {
        var inSampleSize = 1
        if (width > maxDim || height > maxDim) {
            val halfW = width / 2
            val halfH = height / 2
            while (halfW / inSampleSize >= maxDim && halfH / inSampleSize >= maxDim) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    private fun extractJidKey(rawJidObj: Any?, activity: Activity): String? {
        if (rawJidObj != null) {
            // Works for UserJid (contacts)
            runCatching {
                val userJid = FMessageWpp.UserJid(rawJidObj)
                userJid.phoneRawString ?: userJid.userRawString
            }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }

            // Works for GroupJid or any other Jid subclass
            runCatching {
                val method = rawJidObj.javaClass.methods.firstOrNull {
                    it.name == "getRawString" && it.parameterCount == 0
                }
                method?.invoke(rawJidObj) as? String
            }.getOrNull()?.takeIf { it.contains("@") }?.let { return it }

            val str = runCatching { rawJidObj.toString() }.getOrNull()
            if (str != null && str.contains("@")) return str
        }
        // Fallback: Intent extra
        return runCatching {
            activity.intent?.getStringExtra("jid")?.takeIf { it.contains("@") }
        }.getOrNull()
    }

    private fun sanitizeKey(jidKey: String): String {
        for (i in 0 until jidKey.length) {
            val c = jidKey[i]
            val safe = (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') ||
                c == '_' || c == '@' || c == '.' || c == '-'
            if (!safe) return SAFE_NAME_REGEX.replace(jidKey, "_")
        }
        return jidKey
    }

    private fun getPhotoDir(): File {
        return File(Utils.application.filesDir, DIR_NAME)
    }

    private fun centerCropSquare(src: Bitmap, maxSize: Int): Bitmap {
        val side = min(src.width, src.height)
        val x = (src.width - side) / 2
        val y = (src.height - side) / 2
        val square = Bitmap.createBitmap(src, x, y, side, side)
        return if (side > maxSize) {
            val scaled = Bitmap.createScaledBitmap(square, maxSize, maxSize, true)
            if (scaled !== square) square.recycle()
            scaled
        } else {
            square
        }
    }

    private fun makeCircularBitmap(src: Bitmap): Bitmap {
        val size = min(src.width, src.height)
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val radius = size / 2f
        canvas.drawCircle(radius, radius, radius, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        val left = (src.width - size) / 2
        val top = (src.height - size) / 2
        val srcRect = Rect(left, top, left + size, top + size)
        val dstRect = Rect(0, 0, size, size)
        canvas.drawBitmap(src, srcRect, dstRect, paint)
        return output
    }

    private fun dp(activity: Activity, value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            activity.resources.displayMetrics
        ).toInt()
    }

    companion object {
        const val PREF_KEY = "custom_profile_photo"
        private const val CARD_TAG = "wae_custom_pfp_card"
        private const val DIR_NAME = "wae_custom_pfp"
        private const val REQUEST_CODE_PICK_PFP = 47291
        private const val MAX_PHOTO_PX = 1024
        private const val THUMB_PX = 256
        private const val AVATAR_CACHE_MAX_BYTES = 12 * 1024 * 1024
        private val SAFE_NAME_REGEX = Regex("[^a-zA-Z0-9_@.-]")
        private val CARD_HOST_IDS = arrayOf(
            "contact_info_security_card_layout",
            "group_info_security_card_layout"
        )
        private val bypassCustomPhoto = ThreadLocal.withInitial { false }
    }
}
