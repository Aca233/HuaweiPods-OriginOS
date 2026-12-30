package moe.chenxy.huaweipods.hook

import org.junit.Assert.*
import org.junit.Test

class OriginOsSystemUiPluginHostPolicyTest {
    @Test fun loadsOnlyExactPluginPackage() {
        val loader = object : ClassLoader() {}
        assertSame(loader,resolveOriginOsPluginClassLoader(mapOf("com.vivo.systemuiplugin" to loader)))
        assertNull(resolveOriginOsPluginClassLoader(mapOf("evil.app" to loader)))
        assertNull(resolveOriginOsPluginClassLoader(null))
        assertNull(resolveOriginOsPluginClassLoader(mapOf("com.vivo.systemuiplugin" to "wrong")))
    }
    @Test fun exactIdentityDeduplicatesButAllowsNewGenerationLoader() {
        val first = object : ClassLoader() {}; val second = object : ClassLoader() {}
        assertFalse(shouldAttachOriginOsPluginClassLoader("com.vivo.systemuiplugin",first,listOf(first)))
        assertTrue(shouldAttachOriginOsPluginClassLoader("com.vivo.systemuiplugin",second,listOf(first)))
        assertFalse(shouldAttachOriginOsPluginClassLoader("evil.app",second,emptyList()))
        assertFalse(shouldAttachOriginOsPluginClassLoader("com.vivo.systemuiplugin",null,emptyList()))
    }
}
