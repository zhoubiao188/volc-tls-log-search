package com.example.volctls;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import java.util.Arrays;


/**
 * 一次性跑完文章里的所有实验，输出控制台表格。
 *
 * 所有实验共用同一份日志（同一天、同一批内容），只改「索引怎么配」这一个变量，
 * 这样任何一个数字的差异都能归因到配置，而不是数据。
 */
public final class Bench {

    static final int[] BURST_START_SEC = {603 * 60 + 5, 940 * 60 + 12, 1272 * 60 + 30};
    static final int BURST_SECONDS = 40;
    static final int BURST_COUNT = 3;

    private static final Path DATA = Path.of("data");
    private static final Path RAW = DATA.resolve("raw.log");
    private static final Path ENTRIES_LINE = DATA.resolve("entries-line.tsv");
    private static final Path ENTRIES_MERGE = DATA.resolve("entries-merge.tsv");

    public static void main(String[] args) throws Exception {
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 3_000_000;
        int cores = Runtime.getRuntime().availableProcessors();
        String[] argv = {RAW.toString(), String.valueOf(n), "20261213"};

        line("=".repeat(78));
        line("火山引擎 TLS 实战 · 日志检索链路压测   条数=%,d   核数=%d", n, cores);
        line("=".repeat(78));

        // ---------------------------------------------------------- 造数
        if (!Files.exists(RAW)) {
            System.out.println("[gen] 生成日志 ...");
            LogGen.main(argv);
        } else {
            System.out.printf("[gen] 复用已有日志 %s (%,d MB)%n", RAW, Files.size(RAW) / 1048576);
        }
        long t = System.currentTimeMillis();
        System.out.println("[col] " + Collator.run(RAW, ENTRIES_LINE, "line").trim());
        System.out.println("[col] " + Collator.run(RAW, ENTRIES_MERGE, "merge").trim());
        line("[col] 采集耗时 %,d ms（两种模式）", System.currentTimeMillis() - t);

        long rawLines = countLines(RAW);

        // ---------------------------------------------------------- S0 全量扫描
        section("S0  没有索引：全量扫描（一天 300 万条日志）");
        ScanEngine scanner = new ScanEngine(ENTRIES_MERGE);

        Query qErr = query("level=ERROR", "service=order", "statusMin=500", "msg=timeout");
        ScanEngine.Result scan1 = scanner.scanParallel(qErr, 1);
        ScanEngine.Result scan8 = scanner.scanParallel(qErr, cores);
        line("  查询  level=ERROR service=order status>=500 msg=timeout");
        line("  单线程  %8.1f ms  扫 %,d 行  命中 %,d", ms(scan1.takenanos), scan1.lines, scan1.hits);
        line("  %d 线程   %8.1f ms  命中 %,d", cores, ms(scan8.takenanos), scan8.hits);

        Query qUri = query("uri=/api/order");
        ScanEngine.Result scanUri = scanner.scanParallel(qUri, 1);
        line("  查询  uri=/api/order（单线程）  %.1f ms  命中 %,d", ms(scanUri.takenanos), scanUri.hits);

        Query qStatus = query("statusMin=500");
        ScanEngine.Result scanStatus = scanner.scanParallel(qStatus, 1);
        line("  查询  status>=500（单线程）     %.1f ms  命中 %,d", ms(scanStatus.takenanos), scanStatus.hits);

        Query qWild = query("msg=*timeout*");
        ScanEngine.Result scanWild = scanner.scanParallel(qWild, 1);
        line("  查询  msg=*timeout*（单线程）   %.1f ms  命中 %,d", ms(scanWild.takenanos), scanWild.hits);

        // ---------------------------------------------------------- S1 建索引
        section("S1  配好字段索引：同样一天日志，同样那句查询");
        long b0 = System.currentTimeMillis();
        IndexEngine base = new IndexEngine(IndexEngine.Config.base().name("base")).entries(ENTRIES_MERGE);
        base.build(ENTRIES_MERGE);
        long buildMs = System.currentTimeMillis() - b0;
        IndexEngine.Stats st = base.stats();
        long idxBytes = base.save(DATA.resolve("index-base.bin"));
        line("  建索引  %,d ms   %s   索引文件 %.1f MB", buildMs, st, idxBytes / 1048576.0);
        line("  字段字典 %s", base.dictionarySizes());

        double[] idxMs = timeIndex(base, qErr, 5);
        IndexEngine.Result rErr = base.search(qErr);
        line("  同一查询  P50 %6.1f ms / min %6.1f ms  命中 %,d  （%s）",
                idxMs[0], idxMs[1], rErr.hits,
                String.format("%.0f 倍", ms(scan8.takenanos) / idxMs[1]));
        line("  样例：%n%s", indent(rErr.samples.isEmpty() ? "(无命中)" : rErr.samples.get(0), "    "));

        // ---------------------------------------------------------- S2 分词符
        section("S2  分词符少配一个 /：uri 这一列永远搜不出来");
        IndexEngine.Config noSlash = IndexEngine.Config.base().name("no-slash");
        noSlash.delims = " \t=#?:&,.;|\"'()[]{}<>@$";      // 少了 /
        IndexEngine bad = new IndexEngine(noSlash).entries(ENTRIES_MERGE);
        long b1 = System.currentTimeMillis();
        bad.build(ENTRIES_MERGE);
        long badBuild = System.currentTimeMillis() - b1;
        IndexEngine.Result badUri = bad.search(qUri);
        IndexEngine.Result okUri = base.search(qUri);
        line("  正确分词符  uri=/api/order  命中 %,d  （%.1f ms）", okUri.hits, ms(okUri.tookNanos));
        line("  漏配 /     uri=/api/order  命中 %,d  （%.1f ms，建索引 %,d ms）",
                badUri.hits, ms(badUri.tookNanos), badBuild);
        line("  全量扫描   uri=/api/order  命中 %,d  —— 真相是有的，只是索引看不见", scanUri.hits);
        bad = null;
        gc();

        // ---------------------------------------------------------- S3 字段类型
        section("S3  status 配成文本索引：status>=500 静默退化成全表扫描");
        IndexEngine.Config textStatus = IndexEngine.Config.base().name("status-text");
        textStatus.statusNumeric = false;
        IndexEngine textSt = new IndexEngine(textStatus).entries(ENTRIES_MERGE);
        textSt.build(ENTRIES_MERGE);
        IndexEngine.Result fb = textSt.search(qStatus);
        line("  数值索引    status>=500  %.1f ms  命中 %,d", ms(base.search(qStatus).tookNanos),
                base.search(qStatus).hits);
        line("  文本索引    status>=500  fallback=%s  → 实际耗时 %.1f ms（= 全表扫描）",
                fb.fallbackToScan, ms(scanStatus.takenanos));
        IndexEngine.Result eq = textSt.search(query("status=500"));
        line("  文本索引    status=500   等值可以走索引  %.1f ms  命中 %,d", ms(eq.tookNanos), eq.hits);
        textSt = null;
        gc();

        // ---------------------------------------------------------- S4 多行合并
        section("S4  采集端按行切 vs 按行首时间戳合并");
        long lineEntries = countLines(ENTRIES_LINE);
        long mergeEntries = countLines(ENTRIES_MERGE);
        line("  原始物理行        %,d", rawLines);
        line("  按行切 → 条目     %,d  （多出 %,d 条堆栈行，占 %.1f%%）",
                lineEntries, lineEntries - mergeEntries, 100.0 * (lineEntries - mergeEntries) / lineEntries);
        line("  按行首合并 → 条目 %,d", mergeEntries);

        IndexEngine lineIdx = new IndexEngine(IndexEngine.Config.base().name("line")).entries(ENTRIES_LINE);
        long lb = System.currentTimeMillis();
        lineIdx.build(ENTRIES_LINE);
        long lineBuildMs = System.currentTimeMillis() - lb;
        IndexEngine.Result lq = lineIdx.search(query("msg=timed"));
        IndexEngine.Result lqOrphan = lineIdx.search(query("level=UNKNOWN", "msg=timed"));
        IndexEngine.Result mq = base.search(query("msg=timed"));
        IndexEngine.Result mqErr = base.search(query("level=ERROR", "msg=timed"));
        line("  检索 msg=timed      按行切 命中 %,d 条（其中 %,d 条是没有 level 的孤立片段）",
                lq.hits, lqOrphan.hits);
        line("                       合并   命中 %,d 条（其中 %,d 条是完整的 ERROR 日志）",
                mq.hits, mqErr.hits);
        line("  建索引耗时           按行切 %,d ms  合并 %,d ms", lineBuildMs, buildMs);
        line("  索引规模             按行切 %,d postings  合并 %,d postings（+%.1f%%）",
                lineIdx.stats().postings, base.stats().postings,
                100.0 * (lineIdx.stats().postings - base.stats().postings) / base.stats().postings);
        String lineOne = firstErrorText(ENTRIES_LINE);
        String mergedOne = firstErrorText(ENTRIES_MERGE);
        line("  一条 ERROR 日志的正文长度：按行切 %d 字符 / 合并 %d 字符", lineOne.length(), mergedOne.length());
        line("  —— 按行切时，要还原这条异常的完整堆栈得再点开 %d 条相邻日志",
                Math.max(0, countStackIn(mergedOne) - 2));
        lineIdx = null;
        gc();

        // ---------------------------------------------------------- S5 高基数字段
        section("S5  trace_id（" + (mergeEntries / 10000) + " 万个不同值）建索引值不值");
        IndexEngine.Config traceCfg = IndexEngine.Config.base().name("trace");
        traceCfg.indexTrace = true;
        IndexEngine traceIdx = new IndexEngine(traceCfg).entries(ENTRIES_MERGE);
        long tb = System.currentTimeMillis();
        traceIdx.build(ENTRIES_MERGE);
        long traceBuildMs = System.currentTimeMillis() - tb;
        IndexEngine.Stats tst = traceIdx.stats();
        long traceBytes = traceIdx.save(DATA.resolve("index-trace.bin"));
        double heapDelta = (tst.heapBytes - st.heapBytes) / 1048576.0;
        line("  不建 trace  建索引 %,d ms  堆 %s   索引文件 %.1f MB", buildMs, fmtMB(st.heapBytes), idxBytes / 1048576.0);
        line("  建 trace    建索引 %,d ms  堆 %s   索引文件 %.1f MB",
                traceBuildMs, fmtMB(tst.heapBytes), traceBytes / 1048576.0);
        line("  差值        +%,d ms (+%.0f%%)   堆 +%.0f MB   文件 +%.1f MB (×%.1f)",
                traceBuildMs - buildMs, 100.0 * (traceBuildMs - buildMs) / buildMs,
                heapDelta, (traceBytes - idxBytes) / 1048576.0, (double) traceBytes / idxBytes);
        line("  字典条目 %s", traceIdx.dictionarySizes());

        String oneTrace = pickTrace(ENTRIES_MERGE);
        Query qTrace = query("trace=" + oneTrace);
        double[] traceQ = timeIndex(traceIdx, qTrace, 5);
        ScanEngine.Result scanTrace = scanner.scanParallel(qTrace, 1);
        line("  查询 trace=%s  索引 %.1f ms / 全量扫描 %.1f ms  命中 %d",
                qTrace.trace, traceQ[1], ms(scanTrace.takenanos), scanTrace.hits);

        // ---------------------------------------------------------- S6 通配
        section("S6  给关键词加 * 号：索引直接放弃");
        double[] wildIdx = timeIndex(base, qWild, 3);
        IndexEngine.Result wildRes = base.search(qWild);
        line("  msg=timeout   走索引  %.1f ms  命中 %,d", timeIndex(base, query("msg=timeout"), 3)[1],
                base.search(query("msg=timeout")).hits);
        line("  msg=*timeout* fallback=%s  %.1f ms  命中 %,d",
                wildRes.fallbackToScan, ms(scanWild.takenanos), scanWild.hits);

        // ---------------------------------------------------------- S7 告警
        section("S7  告警规则：查询区间 / 评估间隔 配错，错误就从缝里漏过去");
        long[] errTs = allErrorTimestamps(base);
        long dayStart = java.time.Instant.parse("2026-12-13T00:00:00Z").toEpochMilli();
        int threshold = Math.max(50, n / 10000);
        line("  当天 ERROR 共 %,d 条，三次突发（%s），基线约 %.1f 条/分钟，阈值 %d 条/窗口",
                errTs.length, "10:03 / 15:40 / 21:12", errTs.length / 1440.0, threshold);
        AlertEval.Outcome a1 = AlertEval.evaluate(errTs, dayStart, BURST_COUNT, 60, 300, threshold, 0);
        line("  查询 1 分钟 / 每 5 分钟评估 / 不去重     →  %s", a1);
        AlertEval.Outcome a2 = AlertEval.evaluate(errTs, dayStart, BURST_COUNT, 300, 60, threshold, 0);
        line("  查询 5 分钟 / 每 1 分钟评估 / 不去重     →  %s", a2);
        AlertEval.Outcome a3 = AlertEval.evaluate(errTs, dayStart, BURST_COUNT, 300, 60, threshold, 600);
        line("  查询 5 分钟 / 每 1 分钟评估 / 10 分钟去重 →  %s", a3);
        AlertEval.Outcome a4 = AlertEval.evaluate(errTs, dayStart, BURST_COUNT, 300, 300, threshold, 300);
        line("  查询 5 分钟 / 每 5 分钟评估 / 5 分钟去重 →  %s", a4);

        line("=".repeat(78));
        line("完成。数据目录 %s", DATA.toAbsolutePath());
        line("=".repeat(78));
    }

    // ------------------------------------------------------------- helpers

    static Query query(String... kvs) {
        StringBuilder sb = new StringBuilder();
        for (String kv : kvs) {
            if (sb.length() > 0) sb.append('&');
            sb.append(kv);
        }
        return Query.from(Tokenizer.parseParams(sb.toString()));
    }

    static double[] timeIndex(IndexEngine idx, Query q, int runs) {
        double[] t = new double[runs];
        for (int i = 0; i < runs; i++) t[i] = ms(idx.search(q).tookNanos);
        Arrays.sort(t);
        return new double[]{t[runs / 2], t[0]};
    }

    /** ERROR + FATAL 的时间戳，升序 —— 告警评估的输入 */
    static long[] allErrorTimestamps(IndexEngine idx) {
        int[] err = idx.docIds("level", "error");
        int[] fat = idx.docIds("level", "fatal");
        int[] all = new int[err.length + fat.length];
        int i = 0, j = 0, k = 0;
        while (i < err.length && j < fat.length) all[k++] = err[i] < fat[j] ? err[i++] : fat[j++];
        while (i < err.length) all[k++] = err[i++];
        while (j < fat.length) all[k++] = fat[j++];
        long[] ts = idx.timestamps();
        long[] out = new long[all.length];
        for (int x = 0; x < all.length; x++) out[x] = ts[all[x]];
        return out;
    }

    private static String pickTrace(Path entries) throws IOException {
        try (var r = Files.newBufferedReader(entries)) {
            String line;
            int skip = 1000;
            while ((line = r.readLine()) != null) {
                if (skip-- > 0) continue;
                String[] f = new String[Collator.COLS];
                IndexEngine.split(line, f);
                if (!f[Collator.C_TRACE].isEmpty()) return f[Collator.C_TRACE];
            }
        }
        return "0000000000000000";
    }

    private static String firstErrorText(Path entries) throws IOException {
        try (var r = Files.newBufferedReader(entries)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.contains("\tERROR\t")) return IndexEngine.decode(line);
            }
        }
        return "";
    }

    private static int countStackIn(String text) {
        int n = 1;
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n') n++;
        return n;
    }

    static long countLines(Path p) throws IOException {
        long n = 0;
        try (var r = Files.newBufferedReader(p)) {
            while (r.readLine() != null) n++;
        }
        return n;
    }

    static double ms(long nanos) {
        return nanos / 1e6;
    }

    static String fmtMB(long b) {
        return String.format("%.0f MB", b / 1048576.0);
    }

    static void gc() {
        System.gc();
        try {
            Thread.sleep(200);
        } catch (InterruptedException ignore) {
        }
    }

    static void line(String fmt, Object... args) {
        System.out.println(String.format(fmt, args));
    }

    static void section(String title) {
        System.out.println();
        System.out.println("── " + title + " " + "─".repeat(Math.max(0, 76 - title.length() * 2)));
    }

    static String indent(String s, String pad) {
        return pad + s.replace("\n", "\n" + pad);
    }
}
