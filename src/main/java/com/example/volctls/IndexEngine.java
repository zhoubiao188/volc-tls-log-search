package com.example.volctls;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 倒排索引 —— 日志服务「字段索引」那一层。
 *
 * 结构：field -> token -> 升序 docId 数组（就是 posting list）
 * 时间：long[] ts，按 docId 对齐，范围过滤在候选集上做
 * 正文：long[] offset + int[] len，命中后按偏移去源文件里捞那几行（懒加载，不常驻堆）
 *
 * 三种配置开关，对应文章里三个坑：
 *   delims       分词符，少了 / 和 = 这一列就永远搜不到
 *   statusNumeric  status 建成数值索引还是文本索引，决定 status>=500 能不能用上索引
 *   indexTrace    trace_id（300 万个不同值）要不要建索引
 */
public final class IndexEngine {

    public static final class Config {
        public String delims = Tokenizer.DEFAULT_DELIMS;
        public boolean statusNumeric = true;
        public boolean indexTrace = false;
        public String name = "base";

        public static Config base() {
            return new Config();
        }

        public Config name(String n) {
            this.name = n;
            return this;
        }
    }

    public static final class Result {
        public long hits;
        public long tookNanos;
        public boolean fallbackToScan;
        public final List<String> samples = new ArrayList<>();
    }

    public static final class Stats {
        public int docs;
        public long postings;
        public long dictionaryBytes;
        public long heapBytes;
        public String toString() {
            return String.format("docs=%,d postings=%,d dict=%.1fMB heap=%.1fMB",
                    docs, postings, dictionaryBytes / 1048576.0, heapBytes / 1048576.0);
        }
    }

    /** 可增长的 int 数组，比 ArrayList<Integer> 省 5 倍内存 */
    static final class IntArray {
        int[] a = new int[2];
        int n;

        void add(int v) {
            if (n == a.length) a = Arrays.copyOf(a, Math.max(4, n + (n >> 1) + 1));
            a[n++] = v;
        }
    }

    private final Config cfg;
    private final Tokenizer tokenizer;
    private final Map<String, Map<String, IntArray>> postings = new HashMap<>();
    private long[] ts = new long[1024];
    private long[] offset = new long[1024];
    private int[] len = new int[1024];
    private int docs;
    private long totalPostings;
    private long dictBytes;

    public IndexEngine(Config cfg) {
        this.cfg = cfg;
        this.tokenizer = new Tokenizer(cfg.delims, true);
        for (String f : new String[]{"level", "service", "status", "msg", "uri", "trace"}) {
            postings.put(f, new HashMap<>());
        }
    }

    public Config config() {
        return cfg;
    }

    public int docs() {
        return docs;
    }

    public long[] timestamps() {
        return ts;
    }

    // ---------------------------------------------------------------- build

    public IndexEngine build(Path entries) throws IOException {
        long fileSize = Files.size(entries);
        long baseEpoch = Instant.parse("2026-12-13T00:00:00Z").toEpochMilli();
        String[] f = new String[Collator.COLS];

        try (FileChannel ch = FileChannel.open(entries, StandardOpenOption.READ)) {
            MappedByteBuffer buf = ch.map(FileChannel.MapMode.READ_ONLY, 0, fileSize);
            byte[] line = new byte[4096];
            long pos = 0;
            while (pos < fileSize) {
                int n = 0;
                while (pos < fileSize) {
                    byte b = buf.get((int) pos);
                    pos++;
                    if (b == '\n') break;
                    if (n == line.length) line = Arrays.copyOf(line, n * 2);
                    line[n++] = b;
                }
                if (n == 0) continue;
                String s = new String(line, 0, n, StandardCharsets.ISO_8859_1);
                split(s, f);

                int doc = docs;
                ensureCapacity(doc + 1);
                ts[doc] = parseTs(f[Collator.C_TS], baseEpoch);
                offset[doc] = pos - n - 1;
                len[doc] = n;
                docs++;

                addTerms("level", f[Collator.C_LEVEL], doc, 1);
                addTerms("service", f[Collator.C_SERVICE], doc, 1);
                if (cfg.statusNumeric) {
                    addTerms("status", f[Collator.C_STATUS], doc, 1);   // 值本身就是 token，等价于数值索引
                } else {
                    addTerms("status", f[Collator.C_STATUS], doc, 1);   // 文本索引：只能等值，不能比大小
                }
                addTerms("uri", f[Collator.C_URI], doc, 4);
                // 正文索引：msg + 异常堆栈。堆栈里藏着真正的原因，必须能被全文检索到
                String content = f[Collator.C_STACK].isEmpty()
                        ? f[Collator.C_MSG]
                        : (f[Collator.C_STACK].startsWith(f[Collator.C_MSG])
                            ? f[Collator.C_STACK] : f[Collator.C_MSG] + " " + f[Collator.C_STACK]);
                addTerms("msg", content, doc, 48);
                if (cfg.indexTrace) addTerms("trace", f[Collator.C_TRACE], doc, 1);
            }
        }
        return this;
    }

    private void ensureCapacity(int need) {
        if (need <= ts.length) return;
        int cap = Math.max(need, ts.length + (ts.length >> 1));
        ts = Arrays.copyOf(ts, cap);
        offset = Arrays.copyOf(offset, cap);
        len = Arrays.copyOf(len, cap);
    }

    private void addTerms(String field, String value, int doc, int maxTokens) {
        if (value == null || value.isEmpty()) return;
        List<String> toks = tokenizer.tokenize(value, maxTokens);
        if (toks.size() > 1) {
            // 同一条日志里重复出现的词只记一次，否则 posting list 里会出现重复 docId，命中数虚高
            toks.sort(null);
        }
        Map<String, IntArray> m = postings.get(field);
        String prev = null;
        for (String t : toks) {
            if (t.equals(prev)) continue;
            prev = t;
            IntArray arr = m.get(t);
            if (arr == null) {
                arr = new IntArray();
                m.put(t, arr);
                dictBytes += (long) t.length() * 2 + 46;   // String + HashMap.Node 的粗略开销
            }
            arr.add(doc);
            totalPostings++;
        }
    }

    static long parseTs(String s, long baseEpoch) {
        if (s == null || s.length() < 23) return Long.MIN_VALUE;
        int hh = (s.charAt(11) - 48) * 10 + (s.charAt(12) - 48);
        int mm = (s.charAt(14) - 48) * 10 + (s.charAt(15) - 48);
        int ss = (s.charAt(17) - 48) * 10 + (s.charAt(18) - 48);
        int ms = (s.charAt(20) - 48) * 100 + (s.charAt(21) - 48) * 10 + (s.charAt(22) - 48);
        return baseEpoch + hh * 3600_000L + mm * 60_000L + ss * 1000L + ms;
    }

    /** 定长列切分：比 String.split 省一半分配 */
    static void split(String s, String[] out) {
        int col = 0, start = 0;
        int limit = Math.min(Collator.COLS - 1, out.length - 1);
        for (int i = 0; i <= s.length() && col <= limit; i++) {
            if (i == s.length() || s.charAt(i) == '\t') {
                out[col++] = s.substring(start, i);
                start = i + 1;
            }
        }
        while (col < out.length) out[col++] = "";
    }

    // --------------------------------------------------------------- search

    public Result search(Query q) {
        long t0 = System.nanoTime();
        Result res = new Result();
        List<int[]> lists = new ArrayList<>(8);

        if (q.level != null) {
            int[] l = posting("level", q.level.toLowerCase());
            if (l == null) return done(res, t0, 0);
            lists.add(l);
        }
        if (q.service != null) {
            int[] l = posting("service", q.service.toLowerCase());
            if (l == null) return done(res, t0, 0);
            lists.add(l);
        }
        if (q.uri != null) {
            for (String t : tokenizer.tokenizeQuery(q.uri)) {
                int[] l = posting("uri", t);
                if (l == null) return done(res, t0, 0);   // 分词符没配好时走到这里，静默返回 0
                lists.add(l);
            }
        }
        if (q.msg != null) {
            for (String t : tokenizer.tokenizeQuery(q.msg)) {
                int[] l = posting("msg", t);
                if (l == null) return done(res, t0, 0);
                lists.add(l);
            }
        }
        if (q.trace != null) {
            int[] l = cfg.indexTrace ? posting("trace", q.trace.toLowerCase()) : null;
            if (l == null) {
                res.fallbackToScan = true;      // 没建 trace 索引，只能回退全量扫描
                return done(res, t0, -1);
            }
            lists.add(l);
        }
        if (q.statusEq > 0) {
            int[] l = posting("status", String.valueOf(q.statusEq));
            if (l == null) return done(res, t0, 0);
            lists.add(l);
        }
        if (q.statusMin > 0) {
            if (!cfg.statusNumeric) {
                // status 被配成文本索引：只能等值匹配 "500"，没法表达 ">=500"
                res.fallbackToScan = true;
                return done(res, t0, -1);
            }
            int[] l = unionStatusFrom(q.statusMin);
            if (l == null) return done(res, t0, 0);
            lists.add(l);
        }
        if (q.leadingWildcard) {
            // *timeout* 这种前后缀通配，倒排索引直接放弃
            res.fallbackToScan = true;
            return done(res, t0, -1);
        }

        int[] cand;
        if (lists.isEmpty()) {
            cand = rangeAll();          // 只有时间范围，没有检索词
        } else {
            lists.sort((a, b) -> Integer.compare(a.length, b.length));
            cand = lists.get(0);
            for (int i = 1; i < lists.size() && cand.length > 0; i++) {
                cand = intersect(cand, lists.get(i));
            }
        }

        int hit = 0;
        List<Integer> ids = new ArrayList<>();
        for (int id : cand) {
            long t = ts[id];
            if (t < q.fromTs || t > q.toTs) continue;
            hit++;
            if (ids.size() < q.limit) ids.add(id);
        }
        res.hits = hit;
        if (!ids.isEmpty()) {
            try {
                res.samples.addAll(fetch(q, ids));
            } catch (IOException e) {
                res.samples.add("fetch failed: " + e.getMessage());
            }
        }
        return done(res, t0, hit);
    }

    private Result done(Result r, long t0, long hits) {
        r.hits = Math.max(0, hits);
        r.tookNanos = System.nanoTime() - t0;
        return r;
    }

    private int[] posting(String field, String token) {
        Map<String, IntArray> m = postings.get(field);
        if (m == null) return null;
        IntArray a = m.get(token);
        if (a == null || a.n == 0) return null;
        return a.n == a.a.length ? a.a : Arrays.copyOf(a.a, a.n);
    }

    private int[] rangeAll() {
        int[] all = new int[docs];
        for (int i = 0; i < docs; i++) all[i] = i;
        return all;
    }

    /** status>=N：把值 >= N 的 posting list 归并起来 */
    private int[] unionStatusFrom(int min) {
        Map<String, IntArray> m = postings.get("status");
        List<int[]> parts = new ArrayList<>();
        for (Map.Entry<String, IntArray> e : m.entrySet()) {
            try {
                if (Integer.parseInt(e.getKey()) >= min) {
                    IntArray a = e.getValue();
                    parts.add(a.n == a.a.length ? a.a : Arrays.copyOf(a.a, a.n));
                }
            } catch (NumberFormatException ignore) {
            }
        }
        if (parts.isEmpty()) return null;
        parts.sort((a, b) -> Integer.compare(a.length, b.length));
        int[] acc = parts.get(0);
        for (int i = 1; i < parts.size(); i++) acc = union(acc, parts.get(i));
        return acc;
    }

    static int[] intersect(int[] a, int[] b) {
        int[] out = new int[Math.min(a.length, b.length)];
        int i = 0, j = 0, k = 0;
        while (i < a.length && j < b.length) {
            int x = a[i], y = b[j];
            if (x == y) {
                out[k++] = x;
                i++;
                j++;
            } else if (x < y) i++;
            else j++;
        }
        return Arrays.copyOf(out, k);
    }

    static int[] union(int[] a, int[] b) {
        int[] out = new int[a.length + b.length];
        int i = 0, j = 0, k = 0;
        while (i < a.length && j < b.length) {
            if (a[i] < b[j]) out[k++] = a[i++];
            else if (a[i] > b[j]) out[k++] = b[j++];
            else { out[k++] = a[i]; i++; j++; }
        }
        while (i < a.length) out[k++] = a[i++];
        while (j < b.length) out[k++] = b[j++];
        return Arrays.copyOf(out, k);
    }

    /** 按偏移捞正文 —— 只有命中的那几条会被读进来 */
    private List<String> fetch(Query q, List<Integer> ids) throws IOException {
        List<String> out = new ArrayList<>(ids.size());
        try (FileChannel ch = FileChannel.open(Path.of(entriesPath), StandardOpenOption.READ)) {
            for (int id : ids) {
                java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(len[id]);
                ch.read(bb, offset[id]);
                String s = new String(bb.array(), 0, len[id], StandardCharsets.ISO_8859_1);
                out.add(decode(s));
            }
        }
        return out;
    }

    static String decode(String tsv) {
        String[] f = new String[Collator.COLS];
        split(tsv, f);
        StringBuilder sb = new StringBuilder(256);
        sb.append(f[Collator.C_TS]).append("  ").append(f[Collator.C_LEVEL])
                .append("  ").append(f[Collator.C_SERVICE]).append("  status=").append(f[Collator.C_STATUS])
                .append("  cost=").append(f[Collator.C_COST]).append("ms  trace=").append(f[Collator.C_TRACE])
                .append("  ").append(f[Collator.C_URI]).append('\n')
                .append("    ").append(f[Collator.C_MSG]);
        if (!f[Collator.C_STACK].isEmpty()) {
            sb.append('\n').append("    ").append(f[Collator.C_STACK].replace("\\n", "\n    "));
        }
        return sb.toString();
    }

    private String entriesPath = "data/entries-merge.tsv";

    public IndexEngine entries(Path p) {
        this.entriesPath = p.toString();
        return this;
    }

    // ------------------------------------------------------------ serialize

    /** 把索引写成文件，用来量「索引到底占多少磁盘」 */
    public long save(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(file), 1 << 20);
             DataOutputStream out = new DataOutputStream(os)) {
            out.writeInt(docs);
            for (int i = 0; i < docs; i++) out.writeLong(ts[i]);
            for (Map.Entry<String, Map<String, IntArray>> e : postings.entrySet()) {
                out.writeUTF(e.getKey());
                out.writeInt(e.getValue().size());
                for (Map.Entry<String, IntArray> t : e.getValue().entrySet()) {
                    out.writeUTF(t.getKey());
                    out.writeInt(t.getValue().n);
                    for (int i = 0; i < t.getValue().n; i++) out.writeInt(t.getValue().a[i]);
                }
            }
        }
        return Files.size(file);
    }

    public Stats stats() {
        Stats s = new Stats();
        s.docs = docs;
        s.postings = totalPostings;
        s.dictionaryBytes = dictBytes;
        Runtime r = Runtime.getRuntime();
        System.gc();
        try {
            Thread.sleep(120);
        } catch (InterruptedException ignore) {
        }
        s.heapBytes = r.totalMemory() - r.freeMemory();
        return s;
    }

    /** 给统计用：直接把某个 token 的 docId 数组拿出来（升序） */
    public int[] docIds(String field, String token) {
        Map<String, IntArray> m = postings.get(field);
        if (m == null) return new int[0];
        IntArray a = m.get(token == null ? null : token.toLowerCase());
        if (a == null) return new int[0];
        return Arrays.copyOf(a.a, a.n);
    }

    public Map<String, Integer> dictionarySizes() {
        Map<String, Integer> m = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Map<String, IntArray>> e : postings.entrySet()) {
            m.put(e.getKey(), e.getValue().size());
        }
        return m;
    }
}
