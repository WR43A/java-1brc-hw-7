/*
 *  Copyright 2023 The original authors
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package dev.morling.onebrc;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static java.nio.file.StandardOpenOption.READ;

public class CalculateAverage_WR43A {
    private static final int BLOCK = 1 << 20;
    // До 100 байтів на назву, роздільник, температуру, кінець рядка та читання наперед.
    private static final int EXTRA = 128;

    private static double round(double sum, double count) {
        final var value = (Math.round(sum * 10.0) / 10.0) / count;
        return Math.round(value * 10.0) / 10.0;
    }

    private static final class Station {
        final long first, second;
        final byte[] name;
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        long sum, count;

        Station(ByteBuffer data, int pos, int length, long first, long second) {
            this.first = first;
            this.second = second;
            name = new byte[length];
            data.get(pos, name);
        }

        boolean matches(ByteBuffer data, int pos, int length, long a, long b) {
            if (first != a || second != b || name.length != length)
                return false;
            for (int i = 16; i < length; i++) {
                if (data.get(pos + i) != name[i])
                    return false;
            }
            return true;
        }

        void record(int value) {
            sum += value;
            count++;
            min = Math.min(min, value);
            max = Math.max(max, value);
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

    private static final class Table {
        private final Station[] slots = new Station[1 << 15];
        private int size;

        Station get(ByteBuffer data, int pos, int length, long a, long b) {
            // У коротких назв уся послідовність байтів уже є у двох ключах.
            long hash = (a ^ Long.rotateLeft(b, 23)) + length;
            for (int i = 16; i < length; i++)
                hash = 31 * hash + data.get(pos + i);
            int index = (int) ((hash * 0x9E3779B97F4A7C15L) >>> 49);
            Station found;
            while ((found = slots[index]) != null) {
                if (found.matches(data, pos, length, a, b))
                    return found;
                index = (index + 1) & (slots.length - 1);
            }
            if (++size > 10_000)
                throw new IllegalArgumentException("Забагато станцій");
            return slots[index] = new Station(data, pos, length, a, b);
        }

        void mergeInto(Map<String, Station> result) {
            for (Station station : slots) {
                if (station != null) {
                    result.merge(new String(station.name, StandardCharsets.UTF_8), station, Station::merge);
                }
            }
        }
    }

    // SWAR: шукаємо перший байт ';' одразу серед восьми байтів.
    private static long delimiter(long word) {
        long x = word ^ 0x3B3B3B3B3B3B3B3BL;
        return (x - 0x0101010101010101L) & ~x & 0x8080808080808080L;
    }

    private static long before(long word, long mask) {
        // Перший установлений біт позначає роздільник. Якщо mask == 0,
        // зберігаються всі вісім байтів.
        return word & (((mask & -mask) >>> 7) - 1);
    }

    private static int readRow(ByteBuffer data, int pos, Table table) {
        long first = data.getLong(pos);
        long match = delimiter(first);
        // Якщо роздільник уже знайдено, зануляємо другу частину ключа.
        long second = data.getLong(pos + 8);
        long next = delimiter(second) | (((match | -match) >>> 56) & 128);
        first = before(first, match);
        second = before(second, next);
        int length = (Long.numberOfTrailingZeros(match) >>> 3) + (Long.numberOfTrailingZeros(next) >>> 3);
        if ((match | next) == 0) {
            length = 16;
            while (data.get(pos + length) != ';') {
                if (++length > 100)
                    throw new IllegalArgumentException("Назва перевищує 100 байтів");
            }
        }
        Station station = table.get(data, pos, length, first, second);
        int start = pos + length + 1;
        // Допустимі записи: d.d, dd.d, -d.d та -dd.d. У ASCII біт 0x10
        // встановлено в усіх цифрах, але не в '-' або '.'.
        long raw = data.getLong(start);
        int sign = ((int) (raw >>> 4) & 1) - 1;
        int dot = Long.numberOfTrailingZeros(~raw & 0x10101000L) >>> 3;
        // Вирівнюємо значення до формату 0dd.d і прибираємо знак.
        long digits = (raw & ~(sign & 255L)) << (24 - dot * 8);
        int value = ((int) (digits >>> 8) & 15) * 100
                + ((int) (digits >>> 16) & 15) * 10 + ((int) (digits >>> 32) & 15);
        station.record((value ^ sign) - sign);
        return start + dot + 3 + ((byte) (digits >>> 40) == '\r' ? 1 : 0);
    }

    private static void readBlock(FileChannel file, long offset, long size, Table table, ByteBuffer data) throws IOException {
        int prefix = offset == 0 ? 0 : 1;
        int end = prefix + (int) Math.min(BLOCK, size - offset);
        int bytesToRead = prefix + (int) Math.min(BLOCK + EXTRA, size - offset);
        data.clear().limit(bytesToRead);
        while (data.hasRemaining()) {
            int n = file.read(data, offset - prefix + data.position());
            if (n < 0)
                throw new IOException("Файл змінено під час читання");
        }
        // В останньому блоці getLong може зачепити кілька байтів за кінцем файлу.
        // Залишаємо для них місце, але не починаємо там новий рядок.
        if (bytesToRead < end + EXTRA) {
            data.limit(end + EXTRA);
            while (data.hasRemaining())
                data.put((byte) 0);
        }
        data.flip();
        int left = prefix;
        // Рядок обробляє лише блок, у якому він починається.
        if (prefix != 0 && data.get(0) != '\n') {
            while (left < end && data.get(left++) != '\n') {
            }
        }

        // Два незалежні ланцюжки дають процесору змогу перекривати читання
        // однієї половини блоку з обчисленнями для іншої.
        int middle = (left + end) >>> 1;
        while (middle > 0 && middle < end && data.get(middle - 1) != '\n')
            middle++;
        int right = middle;
        while (left < middle && right < end) {
            left = readRow(data, left, table);
            right = readRow(data, right, table);
        }
        while (left < middle)
            left = readRow(data, left, table);
        while (right < end)
            right = readRow(data, right, table);
    }

    public static Map<String, ?> calculate(Path input) throws Exception {
        Map<String, Station> result = new TreeMap<>();
        try (FileChannel file = FileChannel.open(input, READ)) {
            long size = file.size();
            if (size == 0)
                return result;
            int cores = Math.min(64, Runtime.getRuntime().availableProcessors());
            int workers = (int) Math.min((size + BLOCK - 1) / BLOCK, cores);
            // Кожен потік читає суміжні блоки з власного каналу.
            long blocks = (size + BLOCK - 1) / BLOCK;
            try (var pool = Executors.newFixedThreadPool(workers)) {
                var tasks = new ArrayList<Callable<Table>>();
                for (int i = 0; i < workers; i++) {
                    long from = (blocks * i / workers) * BLOCK;
                    long to = (blocks * (i + 1) / workers) * BLOCK;
                    tasks.add(() -> {
                        Table table = new Table();
                        ByteBuffer data = ByteBuffer.allocateDirect(BLOCK + EXTRA + 1).order(ByteOrder.LITTLE_ENDIAN);
                        try (FileChannel channel = FileChannel.open(input, READ)) {
                            for (long pos = from; pos < to; pos += BLOCK) {
                                readBlock(channel, pos, size, table, data);
                            }
                        }
                        return table;
                    });
                }
                for (var future : pool.invokeAll(tasks))
                    future.get().mergeInto(result);
            }
        }
        return result;
    }

    public static void main(String[] args) throws Exception {
        System.out.println(calculate(Path.of(args.length == 0 ? "measurements.txt" : args[0])));
    }
}
