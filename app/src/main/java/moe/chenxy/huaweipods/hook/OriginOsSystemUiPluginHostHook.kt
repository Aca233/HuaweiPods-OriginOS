package moe.chenxy.huaweipods.hook

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import java.lang.reflect.Field
import java.util.Collections
import java.util.IdentityHashMap
import moe.chenxy.huaweipods.platform.RomFamily
import moe.chenxy.huaweipods.platform.RomIntegrationPolicy

internal fun resolveOriginOsPluginClassLoader(
    classLoadersMap: Map<*, *>?,
    pluginPackage: String = RomIntegrationPolicy.VIVO_SYSTEMUI_PLUGIN_PACKAGE,
): ClassLoader? = classLoadersMap?.get(pluginPackage) as? ClassLoader

internal fun shouldAttachOriginOsPluginClassLoader(
    pluginPackage: String?,
    classLoader: ClassLoader?,
    hookedClassLoaders: Collection<ClassLoader>,
    expectedPluginPackage: String = RomIntegrationPolicy.VIVO_SYSTEMUI_PLUGIN_PACKAGE,
): Boolean = pluginPackage == expectedPluginPackage &&
    classLoader != null &&
    hookedClassLoaders.none { it === classLoader }

/**
 * OriginOS 7 `com.vivo.systemuiplugin` has no standalone process; `com.android.systemui` loads
 * `SystemUIPlugin.apk` dynamically via `PluginInstance$PluginFactory.createClassLoader()` and
 * caches the resulting `PathClassLoader` in `PluginInstance.sClassLoaders["com.vivo.systemuiplugin"]`.
 *
 * This host hook runs inside `com.android.systemui` and attaches [OriginOsSystemUiBatteryHook] and
 * [OriginOsSystemUiVolumeDetailHook] onto that exact plugin `ClassLoader`, covering cold boot,
 * runtime plugin reloads, and LSPosed API 102 hot reload.
 */
internal class OriginOsSystemUiPluginHostHook : HookContext() {
    private val lifecycleLock = Any()
    private val hookedClassLoaders: MutableSet<ClassLoader> =
        Collections.newSetFromMap(IdentityHashMap())
    private val activeChildHooks = mutableListOf<HookContext>()

    @Volatile
    private var stopped = false

    private val isOriginOs: Boolean by lazy {
        RomIntegrationPolicy.detect(Build.MANUFACTURER, Build.BRAND) == RomFamily.ORIGIN_OS
    }

    override fun onHook() {
        if (!isOriginOs) return
        stopped = false

        val pluginInstanceClass = runCatching { findClass(PLUGIN_INSTANCE_CLASS) }.getOrNull()
        val pluginFactoryClass = runCatching { findClass(PLUGIN_FACTORY_CLASS) }.getOrNull()
        if (pluginInstanceClass == null && pluginFactoryClass == null) {
            Log.w(TAG, "SystemUI PluginInstance classes not found; OriginOS SystemUIPlugin hooks skipped")
            return
        }

        if (pluginFactoryClass != null) {
            runCatching { hookPluginFactory(pluginFactoryClass) }
                .onSuccess { Log.i(TAG, "Hooked SystemUI PluginInstance\$PluginFactory.createClassLoader") }
                .onFailure { Log.w(TAG, "Failed to hook PluginFactory.createClassLoader", it) }
        }

        if (pluginInstanceClass != null) {
            val existingClassLoader = runCatching {
                val field = pluginInstanceClass.getDeclaredField("sClassLoaders")
                    .apply { isAccessible = true }
                resolveOriginOsPluginClassLoader(field.get(null) as? Map<*, *>)
            }.onFailure {
                Log.w(TAG, "Failed to inspect PluginInstance.sClassLoaders", it)
            }.getOrNull()

            if (existingClassLoader != null) {
                Log.i(TAG, "Resolved already-loaded com.vivo.systemuiplugin ClassLoader from PluginInstance.sClassLoaders")
                attachPluginHooks(existingClassLoader, currentApplicationOrNull())
            }
        }
    }

    override fun onClose() {
        stopped = true
        val toClose = synchronized(lifecycleLock) {
            hookedClassLoaders.clear()
            activeChildHooks.toList().also { activeChildHooks.clear() }
        }
        toClose.asReversed().forEach { child ->
            runCatching { (module as? HookEntry)?.releaseHookContext(child) ?: child.close() }
                .onFailure { Log.w(TAG, "Failed to close OriginOS SystemUIPlugin child hook", it) }
        }
    }

    private fun hookPluginFactory(pluginFactoryClass: Class<*>) {
        val createClassLoaderMethod = pluginFactoryClass.declaredMethods.firstOrNull { method ->
            method.name == "createClassLoader" && method.parameterTypes.isEmpty()
        } ?: error("PluginFactory.createClassLoader() not found")
        createClassLoaderMethod.isAccessible = true

        hookAfter(createClassLoaderMethod) {
            if (stopped) return@hookAfter
            val factory = instance ?: return@hookAfter
            val pluginClassLoader = result as? ClassLoader ?: return@hookAfter
            val pluginPackage = runCatching {
                (factory.field("pluginAppInfo").get(factory) as? ApplicationInfo)?.packageName
            }.getOrNull()
            if (pluginPackage != RomIntegrationPolicy.VIVO_SYSTEMUI_PLUGIN_PACKAGE) return@hookAfter
            val hostContext = runCatching {
                factory.field("hostContext").get(factory) as? Context
            }.getOrNull() ?: currentApplicationOrNull()
            attachPluginHooks(pluginClassLoader, hostContext)
        }
    }

    private fun attachPluginHooks(pluginClassLoader: ClassLoader, hostContext: Context?) {
        val entry = module as? HookEntry ?: return
        val supersededChildren: List<HookContext>
        val batteryHook: OriginOsSystemUiBatteryHook
        val volumeHook: OriginOsSystemUiVolumeDetailHook
        synchronized(lifecycleLock) {
            if (stopped) return
            if (!shouldAttachOriginOsPluginClassLoader(
                    pluginPackage = RomIntegrationPolicy.VIVO_SYSTEMUI_PLUGIN_PACKAGE,
                    classLoader = pluginClassLoader,
                    hookedClassLoaders = hookedClassLoaders,
                )
            ) {
                return
            }
            hookedClassLoaders.add(pluginClassLoader)
            supersededChildren = activeChildHooks.toList()
            activeChildHooks.clear()
            batteryHook = OriginOsSystemUiBatteryHook(hostContext)
            volumeHook = OriginOsSystemUiVolumeDetailHook(hostContext)
            activeChildHooks += batteryHook
            activeChildHooks += volumeHook
        }

        supersededChildren.asReversed().forEach { oldChild ->
            runCatching { entry.releaseHookContext(oldChild) }
                .onFailure { Log.w(TAG, "Failed to close superseded SystemUIPlugin hook", it) }
        }

        Log.i(
            TAG,
            "Attaching OriginOS SystemUIPlugin hooks inside com.android.systemui " +
                "classLoader=${pluginClassLoader.javaClass.simpleName}@${System.identityHashCode(pluginClassLoader)}",
        )
        runCatching {
            entry.loadHook(
                "originos-systemui-battery",
                batteryHook,
                pluginClassLoader,
                RomIntegrationPolicy.SYSTEMUI_PACKAGE,
            )
        }.onFailure {
            Log.w(TAG, "Failed to install OriginOsSystemUiBatteryHook onto SystemUIPlugin ClassLoader", it)
        }
        runCatching {
            entry.loadHook(
                "originos-systemui-volume-detail",
                volumeHook,
                pluginClassLoader,
                RomIntegrationPolicy.SYSTEMUI_PACKAGE,
            )
        }.onFailure {
            Log.w(TAG, "Failed to install OriginOsSystemUiVolumeDetailHook onto SystemUIPlugin ClassLoader", it)
        }
    }

    private fun Any.field(name: String): Field {
        var type: Class<*>? = javaClass
        while (type != null) {
            val currentType = type
            runCatching { return currentType.getDeclaredField(name).apply { isAccessible = true } }
            type = currentType.superclass
        }
        throw NoSuchFieldException(name)
    }

    private companion object {
        const val TAG = "HuaweiPods-OriginSysUiHost"
        const val PLUGIN_INSTANCE_CLASS = "com.android.systemui.shared.plugins.PluginInstance"
        const val PLUGIN_FACTORY_CLASS =
            "com.android.systemui.shared.plugins.PluginInstance\$PluginFactory"
    }
}
