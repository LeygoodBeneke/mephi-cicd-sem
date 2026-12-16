package ru.mephi.converter;

import java.util.Locale;

public final class App {

    private App() {
    }

    public static void main(String[] args) throws Exception {
        // Без аргументов — серверный режим (используется в Docker-образе).
        // Порт берётся из переменной окружения PORT, по умолчанию 8080.
        if (args.length == 0) {
            int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
            ConvertApi api = new ConvertApi(port);
            api.start();
            System.out.println("Temperature converter API listening on :" + port);
            return;
        }

        // CLI-режим: java -jar temp-converter.jar <value> <from> <to>
        if (args.length != 3) {
            System.err.println("Usage: java -jar temp-converter.jar <value> <from: C|F|K> <to: C|F|K>");
            System.exit(1);
        }
        try {
            double value = Double.parseDouble(args[0]);
            double result = TemperatureConverter.convert(value, args[1], args[2]);
            System.out.printf(Locale.ROOT, "%.2f %s = %.2f %s%n",
                    value, args[1].toUpperCase(Locale.ROOT), result, args[2].toUpperCase(Locale.ROOT));
        } catch (NumberFormatException e) {
            System.err.println("Invalid number: " + args[0]);
            System.exit(1);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(1);
        }
    }
}
