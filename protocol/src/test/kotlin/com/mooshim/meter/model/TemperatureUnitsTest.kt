package com.mooshim.meter.model

import org.junit.Assert.assertEquals
import org.junit.Test

class TemperatureUnitsTest {

    @Test
    fun `absolute conversions apply the Kelvin offset`() {
        assertEquals(0f, TemperatureUnits.absKelvinToCelsius(273.15f), 1e-3f)
        assertEquals(100f, TemperatureUnits.absKelvinToCelsius(373.15f), 1e-3f)
        assertEquals(32f, TemperatureUnits.absKelvinToFahrenheit(273.15f), 1e-3f)
        assertEquals(212f, TemperatureUnits.absKelvinToFahrenheit(373.15f), 1e-3f)
    }

    /**
     * The distinction that matters: a *difference* of 1 K is a difference of 1 °C, with no
     * offset. Using the absolute conversion for a range max would shift it by 273.15.
     */
    @Test
    fun `relative conversions scale without offsetting`() {
        assertEquals(1f, TemperatureUnits.relKelvinToCelsius(1f), 1e-6f)
        assertEquals(100f, TemperatureUnits.relKelvinToCelsius(100f), 1e-6f)
        assertEquals(1.8f, TemperatureUnits.relKelvinToFahrenheit(1f), 1e-6f)
        assertEquals(180f, TemperatureUnits.relKelvinToFahrenheit(100f), 1e-6f)
    }

    @Test
    fun `celsius to fahrenheit hits the familiar landmarks`() {
        assertEquals(32f, TemperatureUnits.absCelsiusToFahrenheit(0f), 1e-3f)
        assertEquals(212f, TemperatureUnits.absCelsiusToFahrenheit(100f), 1e-3f)
        assertEquals(-40f, TemperatureUnits.absCelsiusToFahrenheit(-40f), 1e-3f)
    }

    @Test
    fun `the dispatchers pick the right conversion`() {
        assertEquals(0f, TemperatureUnits.convertAbsolute(273.15f, fahrenheit = false), 1e-3f)
        assertEquals(32f, TemperatureUnits.convertAbsolute(273.15f, fahrenheit = true), 1e-3f)
        assertEquals(10f, TemperatureUnits.convertRelative(10f, fahrenheit = false), 1e-6f)
        assertEquals(18f, TemperatureUnits.convertRelative(10f, fahrenheit = true), 1e-6f)
    }

    @Test
    fun `labels match what MeterReading carries`() {
        assertEquals("C", TemperatureUnits.label(fahrenheit = false))
        assertEquals("F", TemperatureUnits.label(fahrenheit = true))
    }
}
