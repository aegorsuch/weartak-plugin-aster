package com.weartak.plugin.aster.service

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.RemoteException
import android.util.Log
import com.weartak.plugin.aster.BuildConfig
import com.weartak.plugin.aster.R
import com.weartak.plugin.aster.transport.AsterTransportHostBinding
import com.weartak.plugin.sdk.WearTakPluginContract
import com.weartak.plugin.sdk.aidl.IWearTakHostCallback
import com.weartak.plugin.sdk.aidl.IWearTakPlugin
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.binder.PluginBinderErrorReporter
import com.weartak.plugin.sdk.binder.PluginBinderGuard
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleEvent
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleMachine
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleTransition
import com.weartak.plugin.sdk.model.MainUiCardParcel
import com.weartak.plugin.sdk.model.MainUiCardTypes
import com.weartak.plugin.sdk.model.PluginCapabilitiesParcel
import com.weartak.plugin.sdk.model.PluginErrorCodes
import com.weartak.plugin.sdk.model.PluginErrorParcel
import com.weartak.plugin.sdk.model.PluginInfoParcel
import com.weartak.plugin.sdk.model.PluginInitParcel
import com.weartak.plugin.sdk.model.PluginLifecycleState
import com.weartak.plugin.sdk.model.PluginMainUiSchemaParcel
import com.weartak.plugin.sdk.model.PluginStatusParcel
import com.weartak.plugin.sdk.model.SettingsApplyMode
import com.weartak.plugin.sdk.model.SettingsApplyResultParcel
import com.weartak.plugin.sdk.model.SettingsSchemaParcel
import com.weartak.plugin.sdk.model.SettingsValidationErrorParcel
import com.weartak.plugin.sdk.validation.ContractValidationResult
import com.weartak.plugin.sdk.validation.MainUiSchemaContractValidator
import com.weartak.plugin.sdk.validation.PluginMetadataValidator
import com.weartak.plugin.sdk.v2.aidl.IWearTakPluginHostControlV2
import com.weartak.plugin.sdk.v3.aidl.IWearTakPluginHostControlV3
import java.util.concurrent.Executors

class AsterWearTakPluginBinder(
    private val lifecycle: PluginLifecycleMachine,
    private val context: Context,
) : IWearTakPlugin.Stub() {
    @Volatile
    private var hostCallback: IWearTakHostCallback? = null
    private val transportLock = Any()
    private var transportHost: AsterTransportHostBinding? = null
    private var transportGeneration = 0L
    private var transportAttached = false
    private val identityWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "aster-host-identity").apply { isDaemon = true }
    }
    private val hostIdentity = AsterHostIdentity(identityWorker)

    private val guard by lazy { PluginBinderGuard(TAG, lifecycle) }

    override fun getPluginInfo() = PluginInfoParcel(
        pluginId = BuildConfig.APPLICATION_ID,
        displayName = context.getString(R.string.plugin_name),
        versionName = BuildConfig.VERSION_NAME,
        packageName = BuildConfig.APPLICATION_ID,
        description = "Experimental Aster Event persistence through the WearTAK plugin SDK.",
    )

    override fun getCapabilities() = PluginCapabilitiesParcel(
        hostedMainUi = true,
        externalMainActivity = true,
    )

    override fun getApiVersion() = WearTakPluginContract.CONTRACT_API_VERSION

    override fun getStatus(): PluginStatusParcel = guard.query(
        operation = "getStatus",
        fallback = PluginStatusParcel(lifecycle.snapshot(), message = "unavailable"),
    ) {
        val status = AsterPluginRuntime.getStatus(lifecycle.snapshot())
        status.copy(extras = withIdentityStatus(status.extras))
    }

    override fun initializePlugin(init: PluginInitParcel?, pluginControl: IWearTakPluginControl?) {
        initializeHost("initializePlugin", init, pluginControl)
    }

    override fun initializePluginV2(
        init: PluginInitParcel?,
        pluginControl: IWearTakPluginControl?,
        pluginControlV2: IWearTakPluginHostControlV2?,
    ) {
        initializeHost("initializePluginV2", init, pluginControl)
    }

    override fun initializePluginV3(
        init: PluginInitParcel?,
        pluginControl: IWearTakPluginControl?,
        pluginControlV2: IWearTakPluginHostControlV2?,
        pluginControlV3: IWearTakPluginHostControlV3?,
    ) {
        initializeHost("initializePluginV3", init, pluginControl)
    }

    private fun initializeHost(
        operation: String,
        init: PluginInitParcel?,
        pluginControl: IWearTakPluginControl?,
    ) {
        val callerUid = Binder.getCallingUid()
        val generation = synchronized(transportLock) { transportGeneration }
        guard.command(
            operation = operation,
            onShutdown = { emitIllegalState(operation) },
        ) {
            if (init != null) {
                when (
                    val result = PluginMetadataValidator.validateInitAgainstPlugin(
                        init,
                        declaredPluginId = BuildConfig.APPLICATION_ID,
                    )
                ) {
                    is ContractValidationResult.Ok -> Unit
                    is ContractValidationResult.Err ->
                        throw IllegalArgumentException("Invalid host initialization: ${result.issues}")
                }
            }
            val verified = AsterTransportHostBinding.discover(context, init, callerUid)
            synchronized(transportLock) {
                if (generation != transportGeneration || (verified != null && !transportAttached)) {
                    verified?.close()
                    throw IllegalStateException("Host binding changed during transport initialization.")
                }
                try {
                    if (verified == null) {
                        hostIdentity.clear()
                    } else {
                        hostIdentity.replace(verified.uid, verified.packageName, pluginControl) {
                            verified.isActive
                        }
                    }
                } catch (failure: RemoteException) {
                    verified?.close()
                    throw failure
                }
                transportHost?.close()
                transportHost = verified
                transportGeneration++
            }
            dispatch(PluginLifecycleEvent.INITIALIZED)
        }
    }

    internal fun attachHost() {
        synchronized(transportLock) {
            if (!transportAttached) {
                transportAttached = true
                transportGeneration++
            }
        }
    }

    internal fun activeTransportBinding(): AsterTransportHostBinding? =
        synchronized(transportLock) {
            transportHost?.takeIf { transportAttached && it.isActive }
        }

    internal fun detachHost() {
        synchronized(transportLock) {
            transportAttached = false
            transportGeneration++
            hostIdentity.clear()
            transportHost?.close()
            transportHost = null
        }
        hostCallback = null
        AsterPluginRuntime.detachHost()
    }

    override fun startPlugin() {
        guard.command(
            operation = "startPlugin",
            onShutdown = { emitIllegalState("startPlugin") },
        ) {
            dispatch(PluginLifecycleEvent.HOST_STARTED)
        }
    }

    override fun stopPlugin() {
        guard.command(
            operation = "stopPlugin",
            onShutdown = { emitIllegalState("stopPlugin") },
        ) {
            dispatch(PluginLifecycleEvent.HOST_STOPPED)
        }
    }

    override fun shutdownPlugin() {
        guard.command(
            operation = "shutdownPlugin",
            onShutdown = { emitIllegalState("shutdownPlugin") },
        ) {
            detachHost()
            dispatch(PluginLifecycleEvent.HOST_SHUTDOWN)
        }
    }

    override fun registerHostCallback(callback: IWearTakHostCallback?) {
        guard.command(
            operation = "registerHostCallback",
            onShutdown = { emitIllegalState("registerHostCallback") },
        ) {
            hostCallback = callback
            AsterPluginRuntime.setHostCallback(callback)
            dispatch(PluginLifecycleEvent.HOST_CALLBACK_REGISTERED)
        }
    }

    override fun unregisterHostCallback(callback: IWearTakHostCallback?) {
        if (hostCallback === callback) {
            hostCallback = null
            AsterPluginRuntime.setHostCallback(null)
        }
    }

    override fun getSettingsSchema() = SettingsSchemaParcel()

    override fun getSettingsValues() = Bundle()

    override fun onHostSettingsChanged(hostSettings: com.weartak.plugin.sdk.model.HostSettingsParcel?) {
        if (hostSettings == null) {
            Log.w(TAG, "Host settings callback omitted its snapshot")
            return
        }
        hostIdentity.settingsChanged(
            Binder.getCallingUid(),
            hostSettings.hostPackageName,
            hostSettings.revision,
        )
    }

    override fun applySettingsWithResult(
        values: Bundle?,
        applyMode: Int,
    ): SettingsApplyResultParcel {
        val valid = values == null || values.isEmpty
        return SettingsApplyResultParcel(
            success = valid,
            applyMode = applyMode,
            values = Bundle(),
            restartRequired = false,
            anyValueChanged = false,
            errors = if (valid) {
                emptyList()
            } else {
                listOf(
                    SettingsValidationErrorParcel(
                        fieldId = "settings",
                        code = "UNSUPPORTED",
                        message = "Aster evaluation plugin declares no settings.",
                    ),
                )
            },
            hostDerivedFieldIds = emptyList(),
        )
    }

    override fun applySettings(values: Bundle?) {
        require(values == null || values.isEmpty) {
            "Aster evaluation plugin declares no settings."
        }
    }

    override fun getMainUiSchema(): PluginMainUiSchemaParcel {
        val state = AsterPluginRuntime.getMainUiState()
        val schema = PluginMainUiSchemaParcel(
            cards = listOf(
                MainUiCardParcel(
                    cardType = MainUiCardTypes.STATUS,
                    cardId = "aster-status",
                    title = "Aster Event (evaluation)",
                    subtitle = state.getString("last_message")?.let {
                        hostedSubtitle(it)
                    },
                ),
                MainUiCardParcel(
                    cardType = MainUiCardTypes.KEY_VALUE_LIST,
                    cardId = "aster-event",
                    title = "Latest Local Event",
                    subtitle = state.getString("event_id") ?: "No local Event committed.",
                ),
            ),
        )
        return when (
            val result = MainUiSchemaContractValidator.validate(
                schema,
                strictV1CardTypesOnly = true,
            )
        ) {
            is ContractValidationResult.Ok -> result.value
            is ContractValidationResult.Err -> MainUiSchemaContractValidator.sanitize(schema)
        }
    }

    override fun getMainUiState() = withIdentityStatus(AsterPluginRuntime.getMainUiState())

    private fun withIdentityStatus(state: Bundle) = state.apply {
        val ready = hostIdentity.current() != null
        putBoolean("host_identity_ready", ready)
        putString("host_identity_status", if (ready) "ready" else "unavailable or incomplete")
    }

    internal fun currentHostIdentity(): AsterHostIdentity.Identity? = hostIdentity.current()

    internal fun closeIdentityWorker() {
        hostIdentity.clear()
        identityWorker.shutdown()
    }

    private fun hostedSubtitle(message: String): String {
        val bytes = message.toByteArray(Charsets.UTF_8)
        var end = minOf(bytes.size, WearTakPluginContract.MAX_MAIN_UI_TITLE_BYTES)
        // The bundled SDK's helper can retain a partial leading byte at this boundary.
        while (end > 0 && end < bytes.size && bytes[end].toInt() and 0xc0 == 0x80) {
            end--
        }
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    override fun invokeMainUiAction(actionId: String?, args: Bundle?) {
        guard.command(
            operation = "invokeMainUiAction",
            onShutdown = { emitIllegalState("invokeMainUiAction") },
        ) {
            if (lifecycle.snapshot() != PluginLifecycleState.RUNNING) {
                AsterPluginRuntime.rejectAction(
                    actionId ?: "unknown",
                    "Start the Aster plugin before invoking host actions.",
                )
            } else if (args != null && !args.isEmpty) {
                AsterPluginRuntime.rejectAction(
                    actionId ?: "unknown",
                    "This evaluation action accepts no arguments.",
                )
            } else {
                AsterPluginRuntime.invokeAction(actionId)
            }
        }
    }

    private fun dispatch(event: PluginLifecycleEvent) {
        when (val transition = lifecycle.dispatch(event)) {
            is PluginLifecycleTransition.Moved ->
                Log.d(TAG, "lifecycle ${transition.previous} -> ${transition.state}")
            is PluginLifecycleTransition.Rejected ->
                Log.w(TAG, "lifecycle transition rejected: ${transition.reason}")
            is PluginLifecycleTransition.Unchanged -> Unit
        }
        AsterPluginRuntime.updateLifecycle(lifecycle.snapshot())
    }

    private fun emitIllegalState(operation: String) {
        PluginBinderErrorReporter.report(
            tag = TAG,
            operation = operation,
            error = PluginErrorParcel(
                code = PluginErrorCodes.ILLEGAL_STATE,
                message = "$operation ignored after shutdown",
                fatal = false,
            ),
            callback = hostCallback,
        )
    }

    private companion object {
        const val TAG = "AsterWearTakPlugin"
    }
}
