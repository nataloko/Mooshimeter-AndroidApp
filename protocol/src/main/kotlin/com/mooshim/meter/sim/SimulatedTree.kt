package com.mooshim.meter.sim

import com.mooshim.meter.protocol.ConfigNode
import com.mooshim.meter.protocol.NodeType

/**
 * A synthetic config tree shaped like a real Mooshimeter's.
 *
 * Derived from the node paths `MooshimeterDevice.initialize` reads and writes
 * (legacy-app MooshimeterDevice.java:232-541). It is a stand-in, not a capture: once a real
 * meter is available, dump its tree at M3 and check the blob into test resources, after which
 * the simulator can replay the genuine article.
 *
 * Shaped to match: `CH1:MAPPING` and `CH2:MAPPING` reach the aux-voltage, resistance and diode
 * inputs through a LINK to one shared subtree, as a real 2018 meter does. An earlier version
 * duplicated those inputs under each channel, which was tidier and wrong — it hid a bug that
 * made half the meter's inputs unreachable on hardware.
 */
object SimulatedTree {

    /** Range ladders, named by their numeric maximum exactly as the firmware names them. */
    private val currentRanges = listOf("0.6")
    private val voltageRanges = listOf("1.2", "60")
    private val temperatureRanges = listOf("350")
    private val auxVoltageRanges = listOf("1.2", "60")
    private val resistanceRanges = listOf("1000", "100000", "10000000")
    private val diodeRanges = listOf("1.7")

    private fun plain(name: String, vararg children: ConfigNode) =
        ConfigNode(NodeType.PLAIN, name, children.toList())

    private fun chooser(name: String, vararg children: ConfigNode) =
        ConfigNode(NodeType.CHOOSER, name, children.toList())

    private fun value(type: NodeType, name: String) = ConfigNode(type, name)

    /** An input: a PLAIN node whose children are its ranges, named numerically. */
    private fun input(name: String, ranges: List<String>) =
        plain(name, *ranges.map { plain(it) }.toTypedArray())

    /**
     * A pointer to somewhere else in the tree. Its own name is the target's path from the root
     * (`ConfigTree.getChosen`, legacy-app ConfigTree.java:132-138).
     */
    private fun link(target: String) = ConfigNode(NodeType.LINK, target)

    private fun channel(name: String, primaryInput: String, primaryRanges: List<String>) = plain(
        name,
        chooser(
            "MAPPING",
            input(primaryInput, primaryRanges),
            input("TEMP", temperatureRanges),
            // Not the shared inputs themselves: real firmware puts one copy of them at the top
            // of the tree and points both channels at it. Duplicating them here instead was
            // what hid a bug that made resistance and diode unreachable on a real meter.
            link("SHARED"),
        ),
        value(NodeType.VAL_U8, "RANGE_I"),
        chooser("ANALYSIS", plain("MEAN"), plain("RMS"), plain("BUFFER")),
        value(NodeType.VAL_FLT, "VALUE"),
        value(NodeType.VAL_FLT, "OFFSET"),
        value(NodeType.VAL_BIN, "BUF"),
        value(NodeType.VAL_U8, "BUF_BPS"),
        value(NodeType.VAL_FLT, "BUF_LSB2NATIVE"),
    )

    fun root(): ConfigNode = plain(
        "",
        plain(
            "ADMIN",
            value(NodeType.VAL_U32, "CRC32"),
            value(NodeType.VAL_BIN, "TREE"),
            value(NodeType.VAL_STR, "DIAGNOSTIC"),
        ),
        value(NodeType.VAL_U8, "PCB_VERSION"),
        value(NodeType.VAL_STR, "NAME"),
        value(NodeType.VAL_U32, "TIME_UTC"),
        value(NodeType.VAL_FLT, "BAT_V"),
        // SHIPMODE, not the SHIPPING this once guessed: the names are read off a real 2018 meter.
        chooser("REBOOT", plain("NORMAL"), plain("SHIPMODE")),
        plain(
            "SAMPLING",
            chooser(
                "RATE",
                plain("125"), plain("250"), plain("500"),
                plain("1000"), plain("2000"), plain("4000"), plain("8000"),
            ),
            chooser("DEPTH", plain("32"), plain("64"), plain("128"), plain("256")),
            chooser("TRIGGER", plain("OFF"), plain("SINGLE"), plain("CONTINUOUS")),
        ),
        // The download half of this subtree is reverse-engineered from the shipping v1.0.55
        // dex — node names from its string pool, sequencing from `MooshimeterDevice.downloadLog`
        // and the notification handlers it installs. It is modelled here so the download
        // pipeline is exercisable without hardware; whether a given meter's firmware actually
        // carries these nodes is what the protocol console answers.
        plain(
            "LOG",
            value(NodeType.VAL_U8, "ON"),
            value(NodeType.VAL_U16, "INTERVAL"),
            value(NodeType.VAL_U8, "STATUS"),
            value(NodeType.VAL_U8, "POLLDIR"),
            plain(
                "INFO",
                value(NodeType.VAL_U16, "INDEX"),
                value(NodeType.VAL_U32, "END_TIME"),
                value(NodeType.VAL_U32, "N_BYTES"),
            ),
            plain(
                "STREAM",
                // Signed: -1 cancels an in-flight download ("LOG:STREAM:INDEX -1").
                value(NodeType.VAL_S16, "INDEX"),
                value(NodeType.VAL_U32, "OFFSET"),
                value(NodeType.VAL_BIN, "DATA"),
            ),
            value(NodeType.VAL_U16, "DELETE"),
        ),
        value(NodeType.VAL_FLT, "REAL_PWR"),
        channel("CH1", "CURRENT", currentRanges),
        channel("CH2", "VOLTAGE", voltageRanges),
        chooser(
            "SHARED",
            input("AUX_V", auxVoltageRanges),
            input("RESISTANCE", resistanceRanges),
            input("DIODE", diodeRanges),
        ),
    )

    /** Range maxima for one input path, e.g. "CH1:MAPPING:RESISTANCE". */
    fun rangesOf(node: ConfigNode): List<Float> =
        node.children.mapNotNull { it.name.toFloatOrNull() }
}
