package com.mooshim.meter.model

/**
 * The meter reports temperature in Kelvin; the UI shows Celsius or Fahrenheit.
 *
 * "Absolute" converts a temperature, "relative" converts a temperature *difference* — which
 * is why relK2C is the identity (a 1 K step is a 1 °C step) while relK2F only scales.
 * Getting these mixed up silently offsets every reading by 273.15.
 *
 * Ported from Util.TemperatureUnitsHelper (legacy-app common/Util.java:472-489).
 */
object TemperatureUnits {
    const val KELVIN_OFFSET = 273.15f
    private const val F_PER_C = 1.8f
    private const val F_AT_ZERO_C = 32.0f

    fun absKelvinToCelsius(k: Float): Float = k - KELVIN_OFFSET
    fun relKelvinToCelsius(k: Float): Float = k

    fun absKelvinToFahrenheit(k: Float): Float = (k - KELVIN_OFFSET) * F_PER_C + F_AT_ZERO_C
    fun relKelvinToFahrenheit(k: Float): Float = k * F_PER_C

    fun absCelsiusToFahrenheit(c: Float): Float = c * F_PER_C + F_AT_ZERO_C

    /** Unit label the UI shows and that [MeterReading] carries. */
    fun label(fahrenheit: Boolean): String = if (fahrenheit) "F" else "C"

    fun convertAbsolute(kelvin: Float, fahrenheit: Boolean): Float =
        if (fahrenheit) absKelvinToFahrenheit(kelvin) else absKelvinToCelsius(kelvin)

    fun convertRelative(kelvin: Float, fahrenheit: Boolean): Float =
        if (fahrenheit) relKelvinToFahrenheit(kelvin) else relKelvinToCelsius(kelvin)
}
