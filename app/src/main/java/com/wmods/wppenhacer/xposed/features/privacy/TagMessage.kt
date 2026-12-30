package com.wmods.wppenhacer.xposed.features.privacy

import android.content.SharedPreferences
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.components.FMessageWpp
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator.getMethodDescriptor
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator.loadForwardClassMethod
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator.loadForwardTagMethod
import com.wmods.wppenhacer.xposed.features.listeners.ConversationItemListener
import com.wmods.wppenhacer.xposed.features.listeners.ConversationItemListener.OnConversationItemListener
import com.wmods.wppenhacer.xposed.utils.DesignUtils
import com.wmods.wppenhacer.xposed.utils.ReflectionUtils
import com.wmods.wppenhacer.xposed.utils.Utils

class TagMessage(loader: ClassLoader, preferences: SharedPreferences) :
    Feature(loader, preferences) {


    override fun doHook() {
        if (!xprefs.getBoolean("hidetag", false)) return

        val method = loadForwardTagMethod(classLoader)
        logDebug(getMethodDescriptor(method))
        val forwardClass = loadForwardClassMethod(classLoader)
        logDebug("ForwardClass: " + forwardClass.name)

        method.hook {
            before {
                val arg = args[0] as Long
                if (arg == 1L) {
                    if (ReflectionUtils.isCalledFromClass(forwardClass)) {
                        args[0] = 0
                    }
                }
            }
        }

        if (xprefs.getBoolean("broadcast_tag", false)) {
            hookBroadcastView()
        }
    }

    private fun hookBroadcastView() {
        val dateId = Utils.getID("date", "id")
        val broadcastIconId = Utils.getID("broadcast_icon", "id")
        if (dateId == 0 || broadcastIconId == 0) return
        val iconState = DesignUtils.getDrawableByName("broadcast_status_icon")?.constantState

        ConversationItemListener.addListener(object : OnConversationItemListener {
            override fun onItemBind(fMessage: FMessageWpp, view: ViewGroup) {
                val isBroadcast = !fMessage.key.isFromMe && fMessage.isBroadcast
                val dateTextView = view.findViewById<TextView>(dateId) ?: return
                val dateWrapper = dateTextView.parent as? ViewGroup ?: return
                val res = dateWrapper.findViewById<View?>(broadcastIconId)
                if (isBroadcast && res == null) {
                    val broadcast = ImageView(dateWrapper.context)
                    broadcast.id = broadcastIconId
                    broadcast.setImageDrawable(
                        iconState?.newDrawable()
                            ?: DesignUtils.getDrawableByName("broadcast_status_icon")
                    )
                    dateWrapper.addView(broadcast, 0)
                } else if (!isBroadcast && res != null) {
                    dateWrapper.removeView(res)
                }
            }
        })
    }

    override fun getPluginName(): String {
        return "Tag Message"
    }
}
