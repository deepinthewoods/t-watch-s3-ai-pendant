package dev.twatch.mic.companion

import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.IntentSender
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import dev.twatch.mic.ble.Protocol
import java.util.regex.Pattern

/** CompanionDeviceManager wrapper: associate with the watch and ask the system to wake us when it advertises. */
class CompanionHelper(context: Context) {
    private val context = context.applicationContext
    private val cdm: CompanionDeviceManager = this.context.getSystemService(CompanionDeviceManager::class.java)
    private val prefs = WatchPrefs(this.context)

    fun associations(): List<AssociationInfo> = runCatching { cdm.myAssociations }.getOrDefault(emptyList())

    fun currentAssociation(): AssociationInfo? = associations().firstOrNull()

    /** MAC address to connect to: from the live association, else the copy we stored. */
    fun watchAddress(): String? =
        currentAssociation()?.deviceMacAddress?.toString()?.uppercase() ?: prefs.macAddress

    fun isAssociated(): Boolean = currentAssociation() != null

    private fun buildRequest(): AssociationRequest {
        val scanFilter = ScanFilter.Builder().setServiceUuid(ParcelUuid(Protocol.SERVICE_UUID)).build()
        val filter = BluetoothLeDeviceFilter.Builder()
            .setNamePattern(Pattern.compile(Pattern.quote(Protocol.ADVERTISED_NAME)))
            .setScanFilter(scanFilter)
            .build()
        return AssociationRequest.Builder()
            .addDeviceFilter(filter)
            .setSingleDevice(false)
            .build()
    }

    /**
     * Starts the system's device chooser. [onPending] must launch the given IntentSender (StartIntentSenderForResult).
     * [onCreated] fires once the association exists.
     */
    fun associate(
        onPending: (IntentSender) -> Unit,
        onCreated: (AssociationInfo) -> Unit,
        onError: (CharSequence?) -> Unit,
    ) {
        cdm.associate(
            buildRequest(),
            ContextCompat.getMainExecutor(context),
            object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) = onPending(intentSender)

                override fun onAssociationCreated(associationInfo: AssociationInfo) {
                    remember(associationInfo)
                    onCreated(associationInfo)
                }

                @Deprecated("Required override of the abstract callback")
                override fun onFailure(error: CharSequence?) = onError(error)
            },
        )
    }

    /** Persists the association details and (re)registers presence observation. Safe to call repeatedly. */
    fun remember(info: AssociationInfo) {
        prefs.associationId = info.id
        prefs.macAddress = info.deviceMacAddress?.toString()?.uppercase()
        startObservingPresence(info)
    }

    /** Re-registers presence observation for every association (idempotent; call on each app start). */
    fun refreshPresenceObservation() {
        associations().firstOrNull()?.let { remember(it) }
    }

    private fun startObservingPresence(info: AssociationInfo) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 36) {
                cdm.startObservingDevicePresence(
                    ObservingDevicePresenceRequest.Builder().setAssociationId(info.id).build(),
                )
            } else {
                @Suppress("DEPRECATION")
                info.deviceMacAddress?.let { cdm.startObservingDevicePresence(it.toString().uppercase()) }
            }
        }.onFailure { Log.w(TAG, "startObservingDevicePresence failed", it) }
    }

    /**
     * Removes the phone's Bluetooth bond with [address] (BluetoothDevice.removeBond is hidden API, hence reflection).
     * Returns false if it could not be done; the caller then sends the user to the Bluetooth settings.
     */
    @android.annotation.SuppressLint("MissingPermission")
    fun removeBond(address: String): Boolean = runCatching {
        val adapter = context.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
        val device = adapter.getRemoteDevice(address)
        if (device.bondState == android.bluetooth.BluetoothDevice.BOND_NONE) return@runCatching true
        android.bluetooth.BluetoothDevice::class.java.getMethod("removeBond").invoke(device) as Boolean
    }.onFailure { Log.w(TAG, "removeBond failed", it) }.getOrDefault(false)

    fun disassociate() {
        for (info in associations()) {
            runCatching {
                if (Build.VERSION.SDK_INT >= 36) {
                    cdm.stopObservingDevicePresence(
                        ObservingDevicePresenceRequest.Builder().setAssociationId(info.id).build(),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    info.deviceMacAddress?.let { cdm.stopObservingDevicePresence(it.toString().uppercase()) }
                }
            }
            runCatching { cdm.disassociate(info.id) }
        }
        prefs.macAddress = null
        prefs.associationId = -1
    }

    private companion object {
        const val TAG = "CompanionHelper"
    }
}
