package com.mooshim.meter.protocol

/**
 * Node types in the Mooshimeter config tree.
 *
 * Wire values are fixed by the firmware and must not be renumbered.
 * Ported from `ConfigTree.NTYPE` (legacy-app ConfigTree.java:36-51).
 *
 * The original also had `NOTSET = -1` as an "unset" sentinel; Kotlin models that
 * absence with null instead.
 */
enum class NodeType(val wire: Int) {
    PLAIN(0),
    LINK(1),
    CHOOSER(2),
    VAL_U8(3),
    VAL_U16(4),
    VAL_U32(5),
    VAL_S8(6),
    VAL_S16(7),
    VAL_S32(8),
    VAL_STR(9),
    VAL_BIN(10),
    VAL_FLT(11),
    ;

    /**
     * Only nodes at or above CHOOSER get a short code, so PLAIN and LINK are unaddressable
     * on the wire. `ConfigTree.java:147`.
     */
    val needsShortCode: Boolean get() = wire >= CHOOSER.wire

    companion object {
        private val byWire = entries.associateBy { it.wire }

        fun fromWire(wire: Int): NodeType? = byWire[wire]
    }
}
