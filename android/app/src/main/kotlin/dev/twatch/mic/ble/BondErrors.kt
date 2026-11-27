package dev.twatch.mic.ble

/**
 * Recognises GATT failures that mean "the phone still has a bond the watch no longer has" (the watch forgot its
 * pairing, e.g. after a flash erase). Pure, so it can be unit-tested.
 */
object BondErrors {
    const val GATT_INSUFFICIENT_AUTHENTICATION = 5
    const val GATT_INSUFFICIENT_ENCRYPTION = 15
    /** Android's catch-all GATT_AUTH_FAIL / "GATT_ERROR with auth failure". */
    const val GATT_AUTH_FAIL = 137
    /** HCI reasons reported as the disconnect status: 0x22 LL response timeout, 0x3D connection terminated due to MIC failure. */
    const val HCI_LL_RESPONSE_TIMEOUT = 0x22
    const val HCI_MIC_FAILURE = 0x3D

    /**
     * @param status the last non-success GATT/disconnect status seen on the link (0 = none)
     * @param duringSetup true if the failure happened before the transfer started (connect, discovery, notification setup),
     *   which is where a rejected encryption shows up as a plain disconnect; the same HCI reasons later in a transfer
     *   are far more likely to be ordinary range / timeout problems.
     */
    fun looksLikeStaleBond(status: Int, duringSetup: Boolean): Boolean = when (status) {
        GATT_INSUFFICIENT_AUTHENTICATION, GATT_INSUFFICIENT_ENCRYPTION, GATT_AUTH_FAIL -> true
        HCI_LL_RESPONSE_TIMEOUT, HCI_MIC_FAILURE -> duringSetup
        else -> false
    }
}
