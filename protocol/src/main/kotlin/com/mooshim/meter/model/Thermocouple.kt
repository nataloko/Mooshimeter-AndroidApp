package com.mooshim.meter.model

import com.mooshim.meter.protocol.MeterLog
import kotlin.math.pow

/**
 * ITS-90 inverse polynomials: thermocouple voltage to temperature.
 *
 * Coefficients are from Omega's tables and are ported verbatim from
 * legacy-app common/ThermocoupleHelper.java, including their imperfections — see [B].
 *
 * Only [K] is reachable from the UI, as the "THERMOCOUPLE K" math mode. The rest are carried
 * over because they were there, and several are explicitly marked as truncated series.
 */
class Thermocouple(
    val label: String,
    private val coefficients: DoubleArray,
    val lowDegC: Double,
    val highDegC: Double,
) {
    /**
     * Converts a thermocouple voltage to degrees Celsius, relative to the cold junction.
     *
     * The polynomial is evaluated in microvolts.
     */
    fun voltsToDegC(volts: Double): Double {
        val microvolts = volts * 1e6
        var out = 0.0
        for ((power, c) in coefficients.withIndex()) {
            out += c * microvolts.pow(power)
        }
        if (coefficients.size != FULL_SERIES_TERMS) {
            MeterLog.current.w(TAG, "Type $label uses a ${coefficients.size}-term series; result is approximate")
        }
        if (out < lowDegC || out > highDegC) {
            MeterLog.current.w(TAG, "Type $label evaluated at ${out}C, outside its $lowDegC..$highDegC range")
        }
        return out
    }

    /** True when [degC] falls inside the range this polynomial was fitted for. */
    fun isInRange(degC: Double): Boolean = degC in lowDegC..highDegC

    companion object {
        private const val TAG = "Thermocouple"

        /** A complete ITS-90 inverse series has ten terms; the truncated tables warn. */
        private const val FULL_SERIES_TERMS = 10

        /** The only type wired to the UI, and the only one with a full series. */
        val K = Thermocouple(
            "K",
            doubleArrayOf(
                0.0,
                2.508355e-2,
                7.860106e-8,
                -2.503131e-10,
                8.315270e-14,
                -1.228034e-17,
                9.804036e-22,
                -4.413030e-26,
                1.057734e-30,
                -1.052755e-35,
            ),
            0.0, 500.0,
        )

        val J = Thermocouple(
            "J",
            doubleArrayOf(0.0, 1.978425e-2, -2.001204e-7, 1.036969e-11, -2.549687e-16),
            0.0, 760.0,
        )

        val T = Thermocouple(
            "T",
            doubleArrayOf(0.0, 2.592800e-2, -7.602961e-7, 4.637791e-11, -2.165394e-15),
            0.0, 400.0,
        )

        val E = Thermocouple(
            "E",
            doubleArrayOf(0.0, 1.7057035e-2, -2.3301759e-7, 6.5435585e-12, -7.3562749e-17),
            0.0, 1000.0,
        )

        val N = Thermocouple(
            "N",
            doubleArrayOf(0.0, 3.8783277e-2, -1.1612344e-6, 6.9525655e-11, -3.0090077e-15),
            0.0, 600.0,
        )

        /**
         * The last coefficient is `-83345952e-10` (= -8.3345952e-3) in the original
         * (ThermocoupleHelper.java:85), which breaks the descending-magnitude pattern every
         * other table follows and looks like a misplaced decimal point for -8.3345952e-10.
         *
         * Ported verbatim rather than "corrected": type B is not reachable from the UI, so
         * nothing here can be validated against a reading. ThermocoupleTest documents the
         * discrepancy with an ignored test.
         */
        val B = Thermocouple(
            "B",
            doubleArrayOf(9.842332e1, 6.997150e-1, -8.4765304e-4, 1.0052644e-6, -83345952e-10),
            250.0, 700.0,
        )

        val R = Thermocouple(
            "R",
            doubleArrayOf(
                0.0, 1.8891380e-1, -9.3835290e-5, 1.3068619e-7, -2.2703580e-10, 3.5145659e-13,
            ),
            -50.0, 250.0,
        )

        val S = Thermocouple(
            "S",
            doubleArrayOf(
                0.0, 1.84949460e-1, -8.00504062e-5, 1.02237430e-7, -1.52248592e-10, 1.88821343e-13,
            ),
            -50.0, 250.0,
        )

        val all: List<Thermocouple> = listOf(K, J, T, E, N, B, R, S)
    }
}
