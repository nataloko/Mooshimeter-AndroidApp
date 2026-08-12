package com.mooshim.meter.protocol

/**
 * A value carried by a config-tree node.
 *
 * The Java used bare `Object` with casts at every use site. The firmware only ever produces
 * four shapes, so they are enumerated here: every integer node type (CHOOSER, U8/U16/U32,
 * S8/S16/S32) decodes to [IntVal], matching `ConfigTree.interpretAggregate`
 * (legacy-app ConfigTree.java:340-382), which widened all of them to `int`.
 */
sealed interface NodeValue {

    @JvmInline
    value class IntVal(val value: Int) : NodeValue

    @JvmInline
    value class FloatVal(val value: Float) : NodeValue

    @JvmInline
    value class StringVal(val value: String) : NodeValue

    /** Not a value class: ByteArray needs structural equals/hashCode. */
    class BytesVal(val value: ByteArray) : NodeValue {
        override fun equals(other: Any?): Boolean =
            this === other || (other is BytesVal && value.contentEquals(other.value))

        override fun hashCode(): Int = value.contentHashCode()

        override fun toString(): String = "BytesVal(${value.size} bytes)"
    }

    companion object {
        fun of(v: Int): NodeValue = IntVal(v)
        fun of(v: Float): NodeValue = FloatVal(v)
        fun of(v: String): NodeValue = StringVal(v)
        fun of(v: ByteArray): NodeValue = BytesVal(v)
    }
}

val NodeValue.asInt: Int? get() = (this as? NodeValue.IntVal)?.value
val NodeValue.asFloat: Float? get() = (this as? NodeValue.FloatVal)?.value
val NodeValue.asString: String? get() = (this as? NodeValue.StringVal)?.value
val NodeValue.asBytes: ByteArray? get() = (this as? NodeValue.BytesVal)?.value

/**
 * Numeric read that tolerates either integer or float storage, which the meter mixes freely
 * (for example CH1:VALUE is a float while CH1:RANGE_I is a chooser index).
 */
val NodeValue.asNumber: Float?
    get() = when (this) {
        is NodeValue.IntVal -> value.toFloat()
        is NodeValue.FloatVal -> value
        else -> null
    }

/** A decoded notification: which node, and its new value. */
data class NodeUpdate(val code: Int, val value: NodeValue)
