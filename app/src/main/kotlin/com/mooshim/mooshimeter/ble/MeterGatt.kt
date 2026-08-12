package com.mooshim.mooshimeter.ble

import java.util.UUID

/**
 * The meter's GATT layout.
 *
 * Two characteristics carry everything: the app writes framed packets to [METER_SERIN] and the
 * meter notifies framed packets back on [METER_SEROUT]. Every node read, write and streaming
 * sample in the whole protocol travels over that pair.
 *
 * UUIDs from `MooshimeterDevice.mUUID` (legacy-app MooshimeterDevice.java:40-42) and
 * `BLEDeviceBase.mServiceUUIDs` (BLEDeviceBase.java:48-49).
 */
object MeterGatt {
    val METER_SERVICE: UUID = UUID.fromString("1BC5FFA0-0200-62AB-E411-F254E005DBD4")

    /** App to meter. */
    val METER_SERIN: UUID = UUID.fromString("1BC5FFA1-0200-62AB-E411-F254E005DBD4")

    /** Meter to app, by notification. */
    val METER_SEROUT: UUID = UUID.fromString("1BC5FFA2-0200-62AB-E411-F254E005DBD4")

    /**
     * A meter sitting in the bootloader advertises this instead of [METER_SERVICE]. The firmware
     * updater is out of scope, so the app only needs to recognise the state and say so rather
     * than leaving the user wondering why the meter will not connect.
     */
    val OAD_SERVICE: UUID = UUID.fromString("1BC5FFC0-0200-62AB-E411-F254E005DBD4")

    /** Client Characteristic Configuration; standard, and how notifications get switched on. */
    val CLIENT_CHARACTERISTIC_CONFIG: UUID =
        UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
}
