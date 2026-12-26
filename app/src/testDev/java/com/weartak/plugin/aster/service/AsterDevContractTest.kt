package com.weartak.plugin.aster.service

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import com.weartak.plugin.aster.BuildConfig
import com.weartak.plugin.aster.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AsterDevContractTest {
    @Test
    fun devManifestUsesIsolatedIdentityAndHostPermission() {
        val context: Context = RuntimeEnvironment.getApplication()
        val service = context.packageManager.getServiceInfo(
            ComponentName(context, AsterWearTakPluginService::class.java), 0,
        )
        assertEquals("com.weartak.plugin.aster.dev", BuildConfig.APPLICATION_ID)
        assertEquals(BuildConfig.APPLICATION_ID, context.packageName)
        assertEquals("com.weartak.wearos.dev.permission.BIND_PLUGIN", service.permission)
        assertTrue(service.exported)
        assertEquals(0, context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE)
        assertEquals("Aster Dev (Evaluation)", context.getString(R.string.plugin_name))
    }
}
