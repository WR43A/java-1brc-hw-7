package dev.morling.onebrc;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static java.nio.channels.FileChannel.MapMode.READ_ONLY;
import static java.nio.file.StandardOpenOption.READ;

public class CalculateAverage_WR43A {
    private static final int BLOCK_SIZE = 64 * 1024 * 1024;
    // Ліміт 1BRC: назва станції до 100 байтів і температура з одним десятковим знаком.
    private static final int OVERLAP = 128;

    private static double round(double sum, double count) {
        final var value = (Math.round(sum * 10.0) / 10.0) / count;
        return Math.round(value * 10.0) / 10.0;
    }

    private static final class Station {
        final byte[] name;
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        long sum;
        long count;

        Station(ByteBuffer bytes, int start, int length) {
            name = new byte[length];
            bytes.get(start, name);
        }

        boolean matches(ByteBuffer bytes, int start, int length) {
            if (name.length != length) return false;
            for (int i = 0; i < length; i++) {
                if (name[i] != bytes.get(start + i)) return false;
            }
            return true;
        }

        void add(int tenths) {
            min = Math.min(min, tenths);
            max = Math.max(max, tenths);
            sum += tenths;
            count++;
        }

        Station merge(Station other) {
            min = Math.min(min, other.min);
            max = Math.max(max, other.max);
            sum += other.sum;
            count += other.count;
            return this;
        }

        @Override
        public String toString() {
            return min / 10.0 + "/" + round(sum / 10.0, count) + "/" + max / 10.0;
        }
    }

    // Кожен потік має свою таблицю. Створюємо рядки UTF-8 лише під час злиття.
    private static final class Table {
        private final Station[] entries = new Station[1 << 15];
        private int size;

        Station get(ByteBuffer bytes, int start, int length, int hash) {
            int mask = entries.length - 1;
            int index = (hash ^ (hash >>> 16)) & mask;
            while (entries[index] != null) {
                if (entries[index].matches(bytes, start, length)) return entries[index];
                index = (index + 1) & mask;
            }
            if (size >= entries.length - 1) throw new IllegalArgumentException("Забагато станцій");
            size++;
            return entries[index] = new Station(bytes, start, length);
        }

        void mergeInto(Map<String, Station> result) {
            for (Station station : entries) {
                if (station != null) {
                    String name = new String(station.name, StandardCharsets.UTF_8);
                    result.merge(name, station, Station::merge);
                }
            }
        }
    }

    private static void readBlock(FileChannel file, long offset, long size, Table table) throws IOException {
        // Рядок належить блоку, у якому він починається. Читаємо байт перед
        // межею та невеликий хвіст, щоб коректно завершити останній рядок.
        int prefix = offset == 0 ? 0 : 1;
        int length = (int) Math.min(size - offset, BLOCK_SIZE);
        long mapped = prefix + Math.min(size - offset, length + OVERLAP);
        ByteBuffer bytes = file.map(READ_ONLY, offset - prefix, mapped);
        int pos = prefix;
        if (prefix != 0 && bytes.get(0) != '\n') {
            while (pos < bytes.limit() && bytes.get(pos++) != '\n') {
                // Залишок попереднього рядка вже враховано в сусідньому блоці.
            }
        }
        while (pos < prefix + length) {
            int start = pos;
            int hash = 0;
            byte ch;
            while ((ch = bytes.get(pos++)) != ';') hash = 31 * hash + ch;
            Station station = table.get(bytes, start, pos - start - 1, hash);

            boolean negative = bytes.get(pos) == '-';
            if (negative) pos++;
            int whole = 0;
            while ((ch = bytes.get(pos++)) != '.') whole = 10 * whole + ch - '0';
            int tenths = 10 * whole + bytes.get(pos++) - '0';
            station.add(negative ? -tenths : tenths);
            if (pos < bytes.limit() && bytes.get(pos) == '\r') pos++;
            if (pos < bytes.limit() && bytes.get(pos++) != '\n') {
                throw new IOException("Некоректне завершення рядка біля байта " + (offset + pos - prefix));
            }
        }
    }

    public static Map<String, ?> calculate(Path input) throws Exception {
        Map<String, Station> result = new TreeMap<>();
        try (FileChannel file = FileChannel.open(input, READ)) {
            long size = file.size();
            if (size == 0) return result;
            int workers = (int) Math.min((size + BLOCK_SIZE - 1) / BLOCK_SIZE,
                    Math.min(Runtime.getRuntime().availableProcessors(), 16));
            try (var pool = Executors.newFixedThreadPool(workers)) {
                var tasks = new ArrayList<Callable<Table>>();
                for (int i = 0; i < workers; i++) {
                    long first = (long) i * BLOCK_SIZE;
                    tasks.add(() -> {
                        Table table = new Table();
                        for (long offset = first; offset < size; offset += (long) workers * BLOCK_SIZE) {
                            readBlock(file, offset, size, table);
                        }
                        return table;
                    });
                }
                for (var future : pool.invokeAll(tasks)) future.get().mergeInto(result);
            }
        }
        return result;
    }

    public static void main(String[] args) throws Exception {
        Path input = Path.of(args.length == 0 ? "measurements.txt" : args[0]);
        System.out.println(calculate(input));
    }
}
