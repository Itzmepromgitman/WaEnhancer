package com.wmods.wppenhacer.xposed.core.patch

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.AssetManager
import android.content.res.Resources
import com.highcapable.kavaref.KavaRef.Companion.asResolver
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.YukiHook
import com.highcapable.yukihookapi.extension.kavaref.hook
import com.highcapable.yukihookapi.extension.kavaref.hookAll
import com.highcapable.yukihookapi.extension.kavaref.resolver.AndroidHiddenApiBypassResolver
import com.highcapable.yukihookapi.extension.kavaref.toClass
import com.highcapable.yukihookapi.extension.kavaref.toClassOrNull
import com.highcapable.yukihookapi.hook.entity.YukiBaseHooker
import com.highcapable.yukihookapi.hook.factory.injectModuleResources
import com.highcapable.yukihookapi.hook.log.YLog
import com.wmods.wppenhacer.BuildConfig
import java.io.File
import java.lang.reflect.Method
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.WeakHashMap

class GlobalResourceHooker : YukiBaseHooker() {

    companion object {
        private const val COPIED_APK_NAME = "wae_module.apk"

        @Volatile
        private var addAssetPathResolved = false

        @Volatile
        private var addAssetPathMethod: Method? = null

        @Volatile
        private var resourcesImplGetAssetsMethod: Method? = null

        private val injectedAssets: MutableSet<AssetManager> =
            Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    }

    private val injectedModulePath: String? by lazy { copyModuleApkToHostFilesDir() }

    private fun copyModuleApkToHostFilesDir(): String? {
        val sourcePath = currentModulePath() ?: return null
        val hostDataDir = appInfo.dataDir.takeIf { it.isNotBlank() } ?: return null
        val hostFilesDir = File(hostDataDir, "files")
        val targetFile = File(hostFilesDir, COPIED_APK_NAME)
        val hashFile = File(hostFilesDir, "$COPIED_APK_NAME.hash")

        return runCatching {
            hostFilesDir.mkdirs()

            val currentFingerprint = getFileFingerprint(sourcePath)
            val savedFingerprint = hashFile.takeIf { it.exists() }?.readText()

            if (currentFingerprint != savedFingerprint || !targetFile.exists()) {
                Files.copy(
                    File(sourcePath).toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
                currentFingerprint?.let { hashFile.writeText(it) }
            }

            targetFile.absolutePath
        }.onFailure {
            YLog.error(
                "Failed to copy module APK to host files dir, falling back to original path",
                it
            )
        }.getOrNull() ?: sourcePath
    }

    private fun currentModulePath(): String? {
        val knownPath = module.sourceDir
        if (!knownPath.isNullOrBlank() && File(knownPath).isFile) return knownPath
        val context = appContext ?: return knownPath
        val currentPath = runCatching {
            context.packageManager.getApplicationInfo(BuildConfig.APPLICATION_ID, 0).sourceDir
        }.getOrNull()?.takeIf { File(it).isFile } ?: return knownPath
        YLog.warn("Module APK $knownPath not found, using $currentPath")
        return currentPath
    }

    private fun getFileFingerprint(path: String): String? {
        val file = File(path)
        if (!file.isFile) return null
        return "${file.length()}:${file.lastModified()}"
    }

    private fun resolveAddAssetPath(assetManager: AssetManager): Method? {
        if (addAssetPathResolved) return addAssetPathMethod
        synchronized(Companion) {
            if (addAssetPathResolved) return addAssetPathMethod
            addAssetPathMethod = runCatching {
                assetManager.asResolver()
                    .processor(AndroidHiddenApiBypassResolver())
                    .optional(silent = true)
                    .firstMethodOrNull {
                        name = "addAssetPath"
                        parameters(String::class)
                    }?.self?.apply { isAccessible = true }
            }.getOrNull()
            addAssetPathResolved = true
            return addAssetPathMethod
        }
    }

    @SuppressLint("DiscouragedPrivateApi")
    private fun injectIntoAssetManager(assetManager: AssetManager) {
        if (!YukiHook.Status.isHostEnvironment) {
            YLog.error("You can only inject module resources in Xposed Environment")
            return
        }
        if (!injectedAssets.add(assetManager)) return

        val pathToInject = injectedModulePath ?: currentModulePath() ?: run {
            injectedAssets.remove(assetManager)
            return
        }

        val method = resolveAddAssetPath(assetManager) ?: return
        runCatching {
            method.invoke(assetManager, pathToInject)
        }.onFailure {
            injectedAssets.remove(assetManager)
            YLog.error("Failed to inject module resources into [$assetManager]", it)
        }
    }

    private fun assetsOf(resourcesImplClass: Class<*>, resourcesImpl: Any): AssetManager? {
        val method = resourcesImplGetAssetsMethod ?: runCatching {
            resourcesImplClass.getDeclaredMethod("getAssets").apply { isAccessible = true }
                .also { resourcesImplGetAssetsMethod = it }
        }.getOrNull() ?: return null
        return runCatching { method.invoke(resourcesImpl) as? AssetManager }.getOrNull()
    }

    override fun onHook() {
        val resourcesImplClass = "android.content.res.ResourcesImpl".toClass()
        resourcesImplClass.resolve().constructor {}.hookAll {
            after {
                var assetManager: AssetManager? = null
                for (i in args.indices) {
                    val arg = args[i]
                    if (arg is AssetManager) {
                        assetManager = arg
                        break
                    }
                }
                val resolved = assetManager ?: assetsOf(resourcesImplClass, instance)
                if (resolved != null) {
                    injectIntoAssetManager(resolved)
                } else {
                    YLog.error("AssetManager not found in ResourcesImpl arguments")
                }
            }
        }

        "android.app.ResourcesManager".toClassOrNull()?.resolve()?.apply {
            firstMethod {
                name = "getResources"
            }.hook {
                after {
                    (result as? Resources)?.injectModuleResources()
                }
            }
        }

        "android.app.ContextImpl".toClass().resolve().optional(silent = true).apply {
            firstMethodOrNull {
                name = "createResources"
            }?.hook {
                after {
                    (result as? Resources)?.injectModuleResources()
                }
            }
            firstMethodOrNull {
                name = "setResources"
            }?.hook {
                after {
                    (args[0] as? Resources)?.injectModuleResources()
                }
            }
            firstMethodOrNull {
                name = "createApplicationContext"
            }?.hook {
                after {
                    (result as? Context)?.injectModuleResources()
                }
            }
            firstMethodOrNull {
                name = "createConfigurationContext"
            }?.hook {
                after {
                    (result as? Context)?.injectModuleResources()
                }
            }
            firstMethodOrNull {
                name = "createDisplayContext"
            }?.hook {
                after {
                    (result as? Context)?.injectModuleResources()
                }
            }
            firstMethodOrNull {
                name = "createActivityContext"
            }?.hook {
                after {
                    (result as? Context)?.injectModuleResources()
                }
            }
        }
    }
}