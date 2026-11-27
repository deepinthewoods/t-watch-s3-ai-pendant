package dev.twatch.mic.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import dev.twatch.mic.log.DebugLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * [GattTransport] backed by [BluetoothGatt]. Android allows a single outstanding GATT operation, so every
 * operation goes through [runOp], which holds a mutex until the matching callback (or a timeout) arrives.
 * Callbacks only complete an operation of the matching [Kind], so unsolicited callbacks (e.g. the automatic MTU
 * exchange on Android 14+) can't be mistaken for the result of something else.
 */
@SuppressLint("MissingPermission") // BLUETOOTH_CONNECT is checked by the caller before a session starts.
class AndroidGattTransport(
    private val context: Context,
    private val device: BluetoothDevice,
) : GattTransport {

    override val events = Channel<TransportEvent>(Channel.UNLIMITED)

    private enum class Kind { SERVICES, MTU, PHY_READ, PHY_SET, DESCRIPTOR, WRITE, READ }

    private class OpResult(val status: Int, val value: ByteArray? = null, val aux: Int = 0) {
        val ok: Boolean get() = status == BluetoothGatt.GATT_SUCCESS
    }

    private class PendingOp(val kind: Kind, val deferred: CompletableDeferred<OpResult>)

    private val opMutex = Mutex()
    @Volatile private var pending: PendingOp? = null
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var connectWait: CompletableDeferred<Boolean>? = null
    @Volatile private var disconnectedSignal = CompletableDeferred<Unit>()
    @Volatile private var disconnectedEventSent = false
    /** True once a connection attempt succeeded; failed attempts must not leave a stale Disconnected event. */
    @Volatile private var established = false
    /** Last MTU the stack reported, including the automatic exchange Android 14+ does when a connection is made. */
    @Volatile private var currentMtu = 23

    @Volatile override var lastFailureStatus: Int = 0
        private set

    /** True while this is a pending autoConnect standby link that no session has adopted yet. */
    @Volatile private var armed = false

    /** Notified (from a binder thread) when a standby link goes up or down. Only used while [armed]. */
    @Volatile var linkListener: ((Boolean) -> Unit)? = null

    /** True while the GATT link is connected. */
    val isLinkUp: Boolean get() = established && !disconnectedSignal.isCompleted

    private var infoChar: BluetoothGattCharacteristic? = null
    private var controlChar: BluetoothGattCharacteristic? = null
    private var dataChar: BluetoothGattCharacteristic? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            DebugLog.i(TAG, "connection state status=$status newState=$newState")
            if (status != BluetoothGatt.GATT_SUCCESS) lastFailureStatus = status
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                established = true
                connectWait?.complete(true)
                if (armed) linkListener?.invoke(true)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                if (armed) {
                    // Standby: with autoConnect the stack keeps trying by itself; just note that the link is down.
                    established = false
                    if (connectWait?.isCompleted == true) connectWait = CompletableDeferred()
                    linkListener?.invoke(false)
                    return
                }
                connectWait?.complete(false)
                pending?.deferred?.complete(OpResult(status.takeIf { it != 0 } ?: -1))
                disconnectedSignal.complete(Unit)
                if (established && !disconnectedEventSent) {
                    disconnectedEventSent = true
                    events.trySend(TransportEvent.Disconnected(status))
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = finish(Kind.SERVICES, OpResult(status))

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            DebugLog.i(TAG, "MTU changed: $mtu status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) currentMtu = mtu
            finish(Kind.MTU, OpResult(status, aux = mtu))
        }

        override fun onPhyRead(g: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) =
            finish(Kind.PHY_READ, OpResult(status, aux = txPhy))

        override fun onPhyUpdate(g: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            DebugLog.i(TAG, "PHY update tx=$txPhy rx=$rxPhy status=$status")
            finish(Kind.PHY_SET, OpResult(status, aux = txPhy))
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) =
            finish(Kind.DESCRIPTOR, OpResult(status))

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
            finish(Kind.WRITE, OpResult(status))

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) = finish(Kind.READ, OpResult(status, value = value))

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            when (c.uuid) {
                Protocol.CONTROL_UUID -> events.trySend(TransportEvent.Control(value))
                Protocol.DATA_UUID -> events.trySend(TransportEvent.Data(value))
            }
        }
    }

    private fun finish(kind: Kind, result: OpResult) {
        if (!result.ok) lastFailureStatus = result.status
        val p = pending ?: return
        if (p.kind == kind) p.deferred.complete(result)
    }

    /** Runs one GATT operation, serialized. Returns null if it could not be issued or timed out. */
    private suspend fun runOp(kind: Kind, timeoutMs: Long, issue: (BluetoothGatt) -> Boolean): OpResult? =
        opMutex.withLock {
            val g = gatt ?: return@withLock null
            val deferred = CompletableDeferred<OpResult>()
            pending = PendingOp(kind, deferred)
            try {
                if (!issue(g)) {
                    DebugLog.w(TAG, "$kind could not be issued")
                    null
                } else {
                    withTimeoutOrNull(timeoutMs) { deferred.await() }.also {
                        if (it == null) DebugLog.w(TAG, "$kind timed out")
                    }
                }
            } finally {
                pending = null
            }
        }

    /**
     * Starts a pending connection with autoConnect = true: the controller connects as soon as the watch advertises,
     * with no app-level scan. A later [connect] (after [adopt]) just waits for / reuses this link.
     */
    fun beginAutoConnect() {
        if (gatt != null) return
        disconnectedSignal = CompletableDeferred()
        disconnectedEventSent = false
        established = false
        connectWait = CompletableDeferred()
        armed = true
        gatt = device.connectGatt(context, true, callback, BluetoothDevice.TRANSPORT_LE)
    }

    /** A session takes over a standby link: stop treating callbacks as standby events and drop anything stale. */
    fun adopt() {
        armed = false
        linkListener = null
        while (events.tryReceive().isSuccess) { /* discard */ }
    }

    override suspend fun connect(): Boolean {
        repeat(CONNECT_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(500)
            if (connectOnce(reuse = attempt == 0 && gatt != null)) return true
            releaseGatt()
        }
        return false
    }

    private suspend fun connectOnce(reuse: Boolean): Boolean {
        val wait: CompletableDeferred<Boolean>
        if (reuse) {
            wait = connectWait ?: CompletableDeferred<Boolean>().also { connectWait = it }
        } else {
            disconnectedSignal = CompletableDeferred()
            disconnectedEventSent = false
            established = false
            wait = CompletableDeferred()
            connectWait = wait
            gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) return false
        }
        val connected = established || (withTimeoutOrNull(CONNECT_TIMEOUT_MS) { wait.await() } ?: false)
        if (!connected) return false

        val disc = runOp(Kind.SERVICES, SERVICES_TIMEOUT_MS) { it.discoverServices() }
        if (disc?.ok != true) return false
        val service = gatt?.getService(Protocol.SERVICE_UUID) ?: run {
            DebugLog.w(TAG, "watch service not found")
            return false
        }
        infoChar = service.getCharacteristic(Protocol.INFO_UUID)
        controlChar = service.getCharacteristic(Protocol.CONTROL_UUID)
        dataChar = service.getCharacteristic(Protocol.DATA_UUID)
        return infoChar != null && controlChar != null && dataChar != null
    }

    override suspend fun requestMtu(mtu: Int): Int? {
        // Android 14+ negotiates 517 by itself at connection time. A repeated request may never be answered, which used
        // to cost 3 s of dead time before START, so only ask when the stack hasn't got a usable MTU yet, and briefly.
        if (currentMtu >= USABLE_MTU) return currentMtu
        val r = runOp(Kind.MTU, MTU_REQUEST_TIMEOUT_MS) { it.requestMtu(mtu) }
        return if (r?.ok == true) r.aux else currentMtu.takeIf { it > 23 }
    }

    override suspend fun requestPhy2M(): Boolean {
        // Fire and forget: the switch is a link-layer procedure that needs no GATT operation slot and may not be
        // confirmed by any callback when the PHY is already 2M. Waiting for it only delayed the session.
        gatt?.setPreferredPhy(
            BluetoothDevice.PHY_LE_2M_MASK,
            BluetoothDevice.PHY_LE_2M_MASK,
            BluetoothDevice.PHY_OPTION_NO_PREFERRED,
        )
        return false
    }

    override fun requestHighPriority() {
        gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
    }

    override suspend fun enableNotifications(characteristic: UUID): Boolean {
        val c = when (characteristic) {
            Protocol.CONTROL_UUID -> controlChar
            Protocol.DATA_UUID -> dataChar
            else -> null
        } ?: return false
        val g = gatt ?: return false
        if (!g.setCharacteristicNotification(c, true)) return false
        val cccd = c.getDescriptor(CCCD_UUID) ?: return false
        val r = runOp(Kind.DESCRIPTOR, OP_TIMEOUT_MS) {
            it.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                BluetoothStatusCodes.SUCCESS
        }
        return r?.ok == true
    }

    override suspend fun writeControl(value: ByteArray): Boolean {
        val c = controlChar ?: return false
        val r = runOp(Kind.WRITE, OP_TIMEOUT_MS) {
            it.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                BluetoothStatusCodes.SUCCESS
        }
        return r?.ok == true
    }

    override suspend fun readInfo(): ByteArray? {
        val c = infoChar ?: return null
        val r = runOp(Kind.READ, OP_TIMEOUT_MS) { it.readCharacteristic(c) }
        return if (r?.ok == true) r.value else null
    }

    override suspend fun disconnect() {
        withContext(NonCancellable) {
            val g = gatt
            if (g != null) {
                g.disconnect()
                withTimeoutOrNull(2_000) { disconnectedSignal.await() }
            }
            releaseGatt()
            events.close()
        }
    }

    private fun releaseGatt() {
        gatt?.close()
        gatt = null
    }

    private companion object {
        const val TAG = "AndroidGattTransport"
        const val CONNECT_ATTEMPTS = 2
        const val USABLE_MTU = 247
        const val MTU_REQUEST_TIMEOUT_MS = 1_500L
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val SERVICES_TIMEOUT_MS = 10_000L
        const val OP_TIMEOUT_MS = 8_000L
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
