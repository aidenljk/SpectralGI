package dev.spectralgi.api;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Unsigned 16-bit samples on a one-nanometre grid. Loaded only by CPU data accessors. */
final class SpectralTable {
    private final int first, last;
    private final char[][] codes;

    SpectralTable(String file, int first, int last, String[] columns) {
        this.first = first;
        this.last = last;
        codes = new char[columns.length][last - first + 1];
        try (var reader = new BufferedReader(new InputStreamReader(Objects.requireNonNull(
                SpectralTable.class.getResourceAsStream("/assets/spectralgi/" + file)), StandardCharsets.US_ASCII))) {
            if (!("nm," + String.join(",", columns)).equals(reader.readLine()))
                throw new IOException("Unexpected spectral columns in " + file);
            for (int i = first; i <= last; i++) {
                String row = reader.readLine();
                if (row == null) throw new IOException("Truncated spectrum in " + file);
                String[] fields = row.split(",", -1);
                if (fields.length != columns.length + 1 || Integer.parseInt(fields[0]) != i)
                    throw new IOException("Invalid spectrum grid in " + file);
                for (int c = 0; c < columns.length; c++) {
                    int code = Integer.parseInt(fields[c + 1]);
                    if (code < 0 || code > 65535) throw new IOException("Invalid spectrum sample in " + file);
                    codes[c][i - first] = (char) code;
                }
            }
            if (reader.readLine() != null) throw new IOException("Unexpected spectrum data in " + file);
        } catch (IOException | NumberFormatException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    double sample(int column, double nm) {
        if (!(nm >= first && nm <= last)) throw new IllegalArgumentException("Outside the measured wavelength range");
        int i = Math.min((int) nm, last - 1) - first;
        char[] row = codes[column];
        return (row[i] + (row[i + 1] - row[i]) * (nm - first - i)) / 65535;
    }
}
