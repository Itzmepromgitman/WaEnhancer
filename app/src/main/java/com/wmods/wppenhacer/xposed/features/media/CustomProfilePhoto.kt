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
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.hook
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.core.components.AlertDialogWpp
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp
import com.wmods.wppenhacer.xposed.core.components.WaContactWpp
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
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
import kotlin.math.min

/**
 * Lets the user assign a custom local profile photo to any contact or group.
 * When a contact's profile screen (ContactInfoActivity / GroupChatInfoActivity)
 * is opened, both the custom "Set photo" and the contact's "Real photo" are
 * displayed side by side with controls to change or reset the photo.
 */
class CustomProfilePhoto(classLoader: ClassLoader, preferences: SharedPreferences) :
    Feature(classLoader, preferences) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingJidByActivity = WeakHashMap<Activity, String>()
    private val cardRefByActivity = WeakHashMap<Activity, WeakReference<LinearLayout>>()

    @Volatile
    private var getProfilePhotoMethod: Method? = null

    override fun doHook() {
        if (!xprefs.getBoolean(PREF_KEY, false)) return

        hookProfilePhotoStream()
        installInfoCard(".ContactInfoActivity", "jid.UserJid")
        installInfoCard(".GroupChatInfoActivity", "jid.GroupJid")
    }

    override fun getPluginName(): String = "Custom Profile Photo"

    private fun hookProfilePhotoStream() {
        runCatching {
            val method = Unobfuscator.loadGetProfilePhotoMethod(classLoader)
            getProfilePhotoMethod = method
            method.hook {
                before {
                    if (!xprefs.getBoolean(PREF_KEY, false)) return@before
                    if (bypassCustomPhoto.get() == true) return@before
                    val contactObj = args.firstOrNull { it != null && WaContactWpp.TYPE.isInstance(it) }
                        ?: return@before
                    val jidKey = runCatching {
                        val userJid = WaContactWpp(contactObj).userJid
                        userJid.phoneRawString ?: userJid.userRawString
                    }.getOrNull() ?: return@before

                    val customFile = getCustomPhotoFile(jidKey)
                    if (customFile.exists() && customFile.length() > 0L) {
                        result = FileInputStream(customFile)
                    }
                }
            }
        }.onFailure { logDebug(it) }
    }

    private fun installInfoCard(activitySuffix: String, jidSuffix: String) {
        runCatching {
            val activityClass = Unobfuscator.findFirstClassUsingName(
                classLoader,
                StringMatchType.EndsWith,
                activitySuffix
            )
            val jidClass = Unobfuscator.findFirstClassUsingName(
                classLoader,
                StringMatchType.EndsWith,
                jidSuffix
            )
            val jidMethod = ReflectionUtils.findMethodUsingFilter(activityClass) {
                it.parameterCount == 0 && jidClass.isAssignableFrom(it.returnType)
            }

            hookActivityResult(activityClass)

            WppCore.addListenerActivity { activity, state ->
                if (!activityClass.isInstance(activity)) return@addListenerActivity
                if (state != WppCore.ActivityChangeState.ChangeType.STARTED &&
                    state != WppCore.ActivityChangeState.ChangeType.RESUMED
                ) return@addListenerActivity

                val weakActivity = WeakReference(activity)
                fun attach(attempt: Int) {
                    val current = weakActivity.get() ?: return
                    if (current.isFinishing || current.isDestroyed) return
                    val decor = current.window?.decorView as? ViewGroup ?: return
                    val rawJidObj = runCatching {
                        ReflectionUtils.callMethod(jidMethod, current)
                    }.getOrNull()
                    val jidKey = extractJidKey(rawJidObj) ?: return

                    val existing = decor.findViewWithTag<LinearLayout>(CARD_TAG)
                    if (existing != null) {
                        bindCard(current, existing, rawJidObj, jidKey)
                        return
                    }

                    val hostId = Utils.getID("contact_info_security_card_layout", "id")
                    val host = if (hostId > 0) current.findViewById<ViewGroup>(hostId) else null
                    if (host == null) {
                        if (attempt < 10) {
                            mainHandler.postDelayed({ attach(attempt + 1) }, 180L)
                        }
                        return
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
                    synchronized(cardRefByActivity) {
                        cardRefByActivity[current] = WeakReference(card)
                    }
                    bindCard(current, card, rawJidObj, jidKey)
                }

                attach(0)
            }
        }.onFailure { logDebug(it) }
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
                        val uri = data.data!!
                        savePickedPhoto(activity, uri, jidKey)
                    }
                    result = null
                }
            }
        }.onFailure { logDebug(it) }
    }

    private fun savePickedPhoto(activity: Activity, uri: Uri, jidKey: String) {
        Utils.executor.execute {
            try {
                val decoded = activity.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream)
                } ?: throw IllegalStateException("Could not read selected image")

                val cropped = centerCropSquare(decoded, MAX_PHOTO_PX)
                val targetFile = getCustomPhotoFile(jidKey)
                targetFile.parentFile?.mkdirs()
                FileOutputStream(targetFile).use { out ->
                    cropped.compress(Bitmap.CompressFormat.JPEG, 92, out)
                }
                if (cropped !== decoded) decoded.recycle()

                mainHandler.post {
                    Utils.showToast("Custom photo set! Reopen chat to refresh everywhere.")
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        activity.recreate()
                    }
                }
            } catch (t: Throwable) {
                logDebug(t)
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
        val customFile = getCustomPhotoFile(jidKey)
        val hasCustom = customFile.exists() && customFile.length() > 0L

        card.removeAllViews()

        // Title
        val title = TextView(activity).apply {
            text = "Custom Profile Photo"
            setTextColor(primaryText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        card.addView(title)

        // Subtitle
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

        // Side-by-side preview row (only shown when a custom photo is set)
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

            val weakActivity = WeakReference(activity)
            Utils.executor.execute {
                val customBmp = runCatching { BitmapFactory.decodeFile(customFile.absolutePath) }.getOrNull()
                val realBmp = loadRealPhotoBitmap(rawJidObj)
                mainHandler.post {
                    val act = weakActivity.get() ?: return@post
                    if (act.isFinishing || act.isDestroyed) return@post
                    if (customBmp != null) {
                        val circular = makeCircularBitmap(customBmp)
                        setCol.imageView.setImageBitmap(circular)
                        setCol.imageView.setOnClickListener { showPreviewDialog(act, "Set photo", customBmp) }
                    }
                    if (realBmp != null) {
                        val circular = makeCircularBitmap(realBmp)
                        realCol.imageView.setImageBitmap(circular)
                        realCol.imageView.setOnClickListener { showPreviewDialog(act, "Real photo", realBmp) }
                    } else {
                        realCol.placeholderText.text = "No photo"
                        realCol.placeholderText.visibility = View.VISIBLE
                    }
                }
            }
        }

        // Action buttons row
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
        val setLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        actions.addView(setBtn, setLp)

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
                    runCatching { customFile.delete() }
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

    private fun showPreviewDialog(activity: Activity, title: String, bitmap: Bitmap) {
        val iv = ImageView(activity).apply {
            setImageBitmap(bitmap)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            val pad = dp(activity, 12)
            setPadding(pad, pad, pad, pad)
        }
        AlertDialogWpp(activity)
            .setTitle(title)
            .setView(iv)
            .setPositiveButton("Close") { dialog, _ -> dialog?.dismiss() }
            .show()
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
            logDebug(it)
            Utils.showToast("Unable to open image picker")
        }
    }

    private fun loadRealPhotoBitmap(rawJidObj: Any?): Bitmap? {
        if (rawJidObj == null) return null
        return try {
            bypassCustomPhoto.set(true)
            val userJid = FMessageWpp.UserJid(rawJidObj)
            val waContact = WaContactWpp.getWaContactFromJid(userJid) ?: return null
            val stream: InputStream = waContact.getProfilePhoto(true)
                ?: waContact.getProfilePhoto(false)
                ?: return null
            stream.use { BitmapFactory.decodeStream(it) }
        } catch (t: Throwable) {
            logDebug(t)
            null
        } finally {
            bypassCustomPhoto.remove()
        }
    }

    private fun extractJidKey(rawJidObj: Any?): String? {
        if (rawJidObj == null) return null
        return runCatching {
            val userJid = FMessageWpp.UserJid(rawJidObj)
            userJid.phoneRawString ?: userJid.userRawString
        }.getOrNull()
    }

    private fun getCustomPhotoFile(jidKey: String): File {
        val safeName = jidKey.replace(Regex("[^a-zA-Z0-9_@.-]"), "_")
        val dir = File(Utils.application.filesDir, DIR_NAME)
        return File(dir, "$safeName.jpg")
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
        private val bypassCustomPhoto = ThreadLocal.withInitial { false }
    }
}
