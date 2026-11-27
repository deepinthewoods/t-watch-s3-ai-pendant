package dev.twatch.mic.ble

import kotlinx.coroutines.channels.ReceiveChannel
import java.util.UUID

/** Things that arrive asynchronously from the link, delivered strictly in arrival order. */
sealed interface TransportEvent {
    class Control(val bytes: ByteArray) : TransportEvent
    class Data(val bytes: ByteArray) : TransportEvent
    /** The link dropped (or was closed). Always the last event. */
    class Disconnected(val status: Int) : TransportEvent
}

/**
 * Abstraction of the GATT central link to the watch. The real implementation ([AndroidGattTransport]) wraps
 * BluetoothGatt and serializes operations internally; tests use a fake. Every suspend operation completes when the
 * underlying GATT operation has completed, so callers can simply call them one after another.
 */
interface GattTransport {
    /** The last non-success GATT / disconnect status seen on this link (0 = none); used to spot a stale bond. */
    val lastFailureStatus: Int get() = 0

    /** Notifications and link events, in order. */
    val events: ReceiveChannel<TransportEvent>

    /** Connect and discover services/characteristics. False if the watch couldn't be reached or lacks the service. */
    suspend fun connect(): Boolean

    /** Requests the MTU; returns the negotiated MTU, or null if it failed. */
    suspend fun requestMtu(mtu: Int): Int?

    /** Best-effort request for LE 2M PHY. Returns true when the 2M PHY is active afterwards. */
    suspend fun requestPhy2M(): Boolean

    /** Best-effort high connection priority (no completion callback exists on Android). */
    fun requestHighPriority()

    suspend fun enableNotifications(characteristic: UUID): Boolean

    /** Write-with-response to the CONTROL characteristic. */
    suspend fun writeControl(value: ByteArray): Boolean

    /** Reads the INFO characteristic; null on failure. */
    suspend fun readInfo(): ByteArray?

    /** Disconnects and releases the link. Idempotent. */
    suspend fun disconnect()
}
