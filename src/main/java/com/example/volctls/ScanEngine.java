package com.example.volctls;

import java.io.IOException;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 没有索引时的检索方式：把文件从头到尾读一遍，每行切 10 列，逐条比对条件。
 *
 * 这就是「某个字段索引配错之后」的真实处境 —— 控制台不报错，
 * 只是每次检索都退化成一次全表扫描。支持按字节区间开多线程并行扫。
 */
public final class ScanEngine {

    public static final class Result {
        public long hits;
        public long takenanos;
        public long lines;
        public final List<String> samples = Collections.synchronizedList(new ArrayList<>());
    }

    private final Path file;
    private final long baseEpoch = Instant.parse("2026-12-13T00:00:00Z").toEpochMilli();

    public ScanEngine(Path file) {
        this.file = file;
    }

    public Result scan(Query q) throws IOException {
        return scanParallel(q, 1);
    }

    public Result scanParallel(Query q, int threads) throws IOException {
        long t0 = System.nanoTime();
        Result r = new Result();
        AtomicLong hits = new AtomicLong();
        AtomicLong lines = new AtomicLong();

        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            MappedByteBuffer buf = ch.map(FileChannel.MapMode.READ_ONLY, 0, size);
            long chunk = size / threads;

            Thread[] ts = new Thread[threads];
            for (int i = 0; i < threads; i++) {
                long from = i * chunk;
                long to = (i == threads - 1) ? size : from + chunk;
                long start = from == 0 ? 0 : afterNewline(buf, from, size);
                long end = to == size ? size : afterNewline(buf, to, size);
                ts[i] = new Thread(() -> scanRange(buf, start, end, q, hits, lines, r.samples));
                ts[i].start();
            }
            for (Thread t : ts) {
                try {
                    t.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        r.hits = hits.get();
        r.lines = lines.get();
        r.takenanos = System.nanoTime() - t0;
        return r;
    }

    private static long afterNewline(MappedByteBuffer buf, long p, long size) {
        while (p < size) {
            if (buf.get((int) p) == '\n') return p + 1;
            p++;
        }
        return size;
    }

    private void scanRange(MappedByteBuffer buf, long from, long to, Query q,
                           AtomicLong hits, AtomicLong lines, List<String> samples) {
        byte[] line = new byte[4096];
        String[] f = new String[Collator.COLS];
        int n = 0;
        long p = from;
        while (p < to) {
            byte b = buf.get((int) p++);
            if (b == '\n') {
                lines.incrementAndGet();
                if (n > 0) {
                    String s = new String(line, 0, n, StandardCharsets.ISO_8859_1);
                    if (match(s, f, q)) {
                        hits.incrementAndGet();
                        if (samples.size() < q.limit) samples.add(IndexEngine.decode(s));
                    }
                }
                n = 0;
            } else {
                if (n == line.length) line = java.util.Arrays.copyOf(line, n * 2);
                line[n++] = b;
            }
        }
    }

    private boolean match(String s, String[] f, Query q) {
        IndexEngine.split(s, f);
        if (q.level != null && !q.level.equalsIgnoreCase(f[Collator.C_LEVEL])) return false;
        if (q.service != null && !q.service.equalsIgnoreCase(f[Collator.C_SERVICE])) return false;
        if (q.statusEq > 0 || q.statusMin > 0) {
            int st;
            try {
                st = Integer.parseInt(f[Collator.C_STATUS]);
            } catch (NumberFormatException e) {
                return false;
            }
            if (q.statusEq > 0 && st != q.statusEq) return false;
            if (q.statusMin > 0 && st < q.statusMin) return false;
        }
        if (q.uri != null && !f[Collator.C_URI].startsWith(q.uri)) return false;
        if (q.msg != null) {
            String m = f[Collator.C_MSG];
            if (m.isEmpty()) return false;
            if (!containsIgnoreCase(m, q.msg)) return false;
        }
        if (q.trace != null && !q.trace.equalsIgnoreCase(f[Collator.C_TRACE])) return false;
        if (q.fromTs != Long.MIN_VALUE || q.toTs != Long.MAX_VALUE) {
            long t = IndexEngine.parseTs(f[Collator.C_TS], baseEpoch);
            if (t < q.fromTs || t > q.toTs) return false;
        }
        return true;
    }

    static boolean containsIgnoreCase(String hay, String needle) {
        int hn = hay.length(), nn = needle.length();
        if (nn == 0) return true;
        outer:
        for (int i = 0; i + nn <= hn; i++) {
            for (int j = 0; j < nn; j++) {
                char a = hay.charAt(i + j), b = needle.charAt(j);
                if (a != b && Character.toLowerCase(a) != Character.toLowerCase(b)) continue outer;
            }
            return true;
        }
        return false;
    }
}
