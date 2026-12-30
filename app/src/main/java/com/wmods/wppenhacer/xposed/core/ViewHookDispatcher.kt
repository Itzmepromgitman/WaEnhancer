package com.wmods.wppenhacer.xposed.core

import android.view.View
import android.widget.FrameLayout
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.hook
import com.highcapable.yukihookapi.hook.param.PackageParam
import com.wmods.wppenhacer.xposed.utils.YukiLog

object ViewHookDispatcher {

    fun interface ViewListener {
        fun onView(view: View)
    }

    fun interface SetFlagsFilter {
        fun filter(view: View, flags: Int, mask: Int): Int
    }

    fun interface MeasureListener {
        fun onMeasured(view: FrameLayout)
    }

    class DeferredSetFlags internal constructor(
        private val packageParam: PackageParam,
        private val filter: SetFlagsFilter
    ) {
        @Volatile
        private var active = false

        fun activate() {
            if (active) return
            synchronized(this) {
                if (active) return
                onSetFlags(packageParam, filter)
                active = true
            }
        }
    }

    @Volatile
    private var attachListeners: Array<ViewListener> = emptyArray()

    @Volatile
    private var detachListeners: Array<ViewListener> = emptyArray()

    @Volatile
    private var setFlagsFilters: Array<SetFlagsFilter> = emptyArray()

    @Volatile
    private var frameMeasureListeners: Array<MeasureListener> = emptyArray()

    private val registerLock = Any()

    @Volatile
    private var attachHooked = false

    @Volatile
    private var detachHooked = false

    @Volatile
    private var setFlagsHooked = false

    @Volatile
    private var frameMeasureHooked = false

    fun onAttachedToWindow(packageParam: PackageParam, listener: ViewListener) {
        synchronized(registerLock) {
            attachListeners = attachListeners + listener
            if (attachHooked) return
            hookViewLifecycle(packageParam, "onAttachedToWindow") { attachListeners }
            attachHooked = true
        }
    }

    fun onDetachedFromWindow(packageParam: PackageParam, listener: ViewListener) {
        synchronized(registerLock) {
            detachListeners = detachListeners + listener
            if (detachHooked) return
            hookViewLifecycle(packageParam, "onDetachedFromWindow") { detachListeners }
            detachHooked = true
        }
    }

    fun onSetFlags(packageParam: PackageParam, filter: SetFlagsFilter) {
        synchronized(registerLock) {
            setFlagsFilters = setFlagsFilters + filter
            if (setFlagsHooked) return
            packageParam.apply {
                View::class.java.resolve().firstMethod {
                    name = "setFlags"
                    parameters(Int::class, Int::class)
                }.hook {
                    before {
                        val filters = setFlagsFilters
                        if (filters.isEmpty()) return@before
                        val view = instance as View
                        val original = args[0] as Int
                        val mask = args[1] as Int
                        var flags = original
                        for (i in filters.indices) {
                            try {
                                flags = filters[i].filter(view, flags, mask)
                            } catch (t: Throwable) {
                                YukiLog.log(t)
                            }
                        }
                        if (flags != original) args[0] = flags
                    }
                }
            }
            setFlagsHooked = true
        }
    }

    fun deferSetFlags(packageParam: PackageParam, filter: SetFlagsFilter) =
        DeferredSetFlags(packageParam, filter)

    fun onFrameLayoutMeasured(packageParam: PackageParam, listener: MeasureListener) {
        synchronized(registerLock) {
            frameMeasureListeners = frameMeasureListeners + listener
            if (frameMeasureHooked) return
            packageParam.apply {
                FrameLayout::class.java.resolve().firstMethod {
                    name = "onMeasure"
                    parameters(Int::class, Int::class)
                }.hook {
                    after {
                        val listeners = frameMeasureListeners
                        if (listeners.isEmpty()) return@after
                        val view = instance as FrameLayout
                        for (i in listeners.indices) {
                            try {
                                listeners[i].onMeasured(view)
                            } catch (t: Throwable) {
                                YukiLog.log(t)
                            }
                        }
                    }
                }
            }
            frameMeasureHooked = true
        }
    }

    private inline fun hookViewLifecycle(
        packageParam: PackageParam,
        methodName: String,
        crossinline listenersProvider: () -> Array<ViewListener>
    ) {
        packageParam.apply {
            View::class.java.resolve().firstMethod {
                name = methodName
                emptyParameters()
            }.hook {
                after {
                    val listeners = listenersProvider()
                    if (listeners.isEmpty()) return@after
                    val view = instance as View
                    for (i in listeners.indices) {
                        try {
                            listeners[i].onView(view)
                        } catch (t: Throwable) {
                            YukiLog.log(t)
                        }
                    }
                }
            }
        }
    }
}
