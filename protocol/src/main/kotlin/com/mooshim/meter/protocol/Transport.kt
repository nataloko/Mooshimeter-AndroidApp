package com.mooshim.meter.protocol

import kotlinx.coroutines.flow.Flow

/** A 20-byte packet from the meter, stamped when the notification arrived. */
class TimedBytes(val timestampNanos: Long, val bytes: ByteArray)

/**
 * The seam between the protocol and however bytes actually move.
 *
 * Two implementations exist: one over GATT (writes METER_SERIN 1BC5FFA1, reads notifications
 * from METER_SEROUT 1BC5FFA2) and one in-memory simulator. Putting the seam this low means
 * the simulator drives the *real* ConfigTree, framing and value codec rather than
 * reimplementing the device — so a bug found against the simulator is a real bug.
 */
interface Transport {
    /** Send one framed packet: `[seq][payload <= 19]`, so at most 20 bytes. */
    suspend fun write(packet: ByteArray)

    /** Notifications from the meter, in arrival order. Packets may arrive out of sequence. */
    val inbound: Flow<TimedBytes>
}

/**
 * Persistent store for downloaded config trees, keyed by the CRC32 the meter reports.
 *
 * Deliberately not DataStore: entries are a few kB of zlib blob each and unbounded in count,
 * and DataStore rewrites its whole file per commit.
 */
interface TreeCache {
    fun get(crc: Int): ByteArray?
    fun put(crc: Int, blob: ByteArray)
}

/** For unit tests and for a first connect before anything is cached. */
class InMemoryTreeCache : TreeCache {
    private val entries = mutableMapOf<Int, ByteArray>()
    override fun get(crc: Int): ByteArray? = entries[crc]
    override fun put(crc: Int, blob: ByteArray) { entries[crc] = blob }
}
