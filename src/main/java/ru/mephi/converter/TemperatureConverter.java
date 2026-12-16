package ru.mephi.converter;

public final class TemperatureConverter {

    private static final double ABSOLUTE_ZERO_C = -273.15;

    private TemperatureConverter() {
    }

    public static double convert(double value, String from, String to) {
        String source = normalize(from);
        String target = normalize(to);
        double celsius = toCelsius(value, source);
        if (celsius < ABSOLUTE_ZERO_C) {
            throw new IllegalArgumentException("Temperature below absolute zero: " + value + " " + source);
        }
        return fromCelsius(celsius, target);
    }

    private static String normalize(String scale) {
        String upper = scale.toUpperCase();
        if (!upper.equals("C") && !upper.equals("F") && !upper.equals("K")) {
            throw new IllegalArgumentException("Unknown scale: " + scale + " (expected C, F or K)");
        }
        return upper;
    }

    private static double toCelsius(double value, String scale) {
        return switch (scale) {
            case "C" -> value;
            case "F" -> (value - 32) * 5 / 9;
            case "K" -> value + ABSOLUTE_ZERO_C;
            default -> throw new IllegalArgumentException("Unknown scale: " + scale);
        };
    }

    private static double fromCelsius(double celsius, String scale) {
        return switch (scale) {
            case "C" -> celsius;
            case "F" -> celsius * 9 / 5 + 32;
            case "K" -> celsius - ABSOLUTE_ZERO_C;
            default -> throw new IllegalArgumentException("Unknown scale: " + scale);
        };
    }
}
