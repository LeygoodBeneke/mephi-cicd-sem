package ru.mephi.converter;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TemperatureConverterTest {

    @Test
    void celsiusToFahrenheit() {
        assertEquals(212.0, TemperatureConverter.convert(100, "C", "F"), 1e-9);
        assertEquals(32.0, TemperatureConverter.convert(0, "C", "F"), 1e-9);
        assertEquals(-40.0, TemperatureConverter.convert(-40, "C", "F"), 1e-9);
    }

    @Test
    void fahrenheitToCelsius() {
        assertEquals(100.0, TemperatureConverter.convert(212, "F", "C"), 1e-9);
        assertEquals(0.0, TemperatureConverter.convert(32, "F", "C"), 1e-9);
    }

    @Test
    void celsiusToKelvin() {
        assertEquals(273.15, TemperatureConverter.convert(0, "C", "K"), 1e-9);
        assertEquals(373.15, TemperatureConverter.convert(100, "C", "K"), 1e-9);
    }

    @Test
    void kelvinToCelsius() {
        assertEquals(0.0, TemperatureConverter.convert(273.15, "K", "C"), 1e-9);
    }

    @Test
    void sameScaleReturnsSameValue() {
        assertEquals(36.6, TemperatureConverter.convert(36.6, "C", "C"), 1e-9);
    }

    @Test
    void lowercaseScalesAccepted() {
        assertEquals(212.0, TemperatureConverter.convert(100, "c", "f"), 1e-9);
    }

    @Test
    void unknownScaleRejected() {
        assertThrows(IllegalArgumentException.class, () -> TemperatureConverter.convert(1, "X", "C"));
        assertThrows(IllegalArgumentException.class, () -> TemperatureConverter.convert(1, "C", "X"));
    }

    @Test
    void belowAbsoluteZeroRejected() {
        assertThrows(IllegalArgumentException.class, () -> TemperatureConverter.convert(-300, "C", "F"));
        assertThrows(IllegalArgumentException.class, () -> TemperatureConverter.convert(-1, "K", "C"));
    }
}
