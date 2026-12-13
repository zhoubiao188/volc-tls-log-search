package com.example.volctls;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * 一个极简的「日志检索接口」，用来复现「同一个接口，建索引前后耗时差一个数量级」。
 *
 *   GET /search?engine=index&level=ERROR&service=order&statusMin=500&msg=timeout
 *   GET /search?engine=scan&level=ERROR&service=order&statusMin=500&msg=timeout&threads=8
 *   GET /stats
 *
 * 用法：ConsoleApi <entries.tsv> <port>
 */
public final class ConsoleApi {

    private static IndexEngine index;
    private static ScanEngine scan;
    private static Path entries;

    public static void main(String[] args) throws Exception {
        entries = Path.of(args.length > 0 ? args[0] : "data/entries-merge.tsv");
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 18300;

        long t0 = System.currentTimeMillis();
        index = new IndexEngine(IndexEngine.Config.base()).entries(entries);
        index.build(entries);
        System.out.printf("index built in %,d ms  %s%n", System.currentTimeMillis() - t0, index.stats());
        scan = new ScanEngine(entries);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.createContext("/search", ConsoleApi::search);
        server.createContext("/stats", ConsoleApi::stats);
        server.start();
        System.out.println("listening on http://127.0.0.1:" + port);
    }

    private static void search(HttpExchange ex) throws IOException {
        Map<String, String> p = Tokenizer.parseParams(ex.getRequestURI().getRawQuery());
        Query q = Query.from(p);
        String engine = p.getOrDefault("engine", "index");
        int threads = Integer.parseInt(p.getOrDefault("threads", "1"));

        long t0 = System.nanoTime();
        long took;
        long hits;
        StringBuilder samples = new StringBuilder();
        String note = "";

        if ("scan".equals(engine)) {
            ScanEngine.Result r = scan.scanParallel(q, threads);
            took = r.takenanos;
            hits = r.hits;
            synchronized (r.samples) {
                for (String s : r.samples) samples.append(s).append("\n---\n");
            }
            note = "full-scan";
        } else {
            IndexEngine.Result r = index.search(q);
            if (r.fallbackToScan) {
                // 索引用不上（字段类型错 / 通配 / 没建索引）→ 自动回落全量扫描
                ScanEngine.Result s = scan.scan(q);
                took = s.takenanos;
                hits = s.hits;
                synchronized (s.samples) {
                    for (String x : s.samples) samples.append(x).append("\n---\n");
                }
                note = "fallback-to-scan";
            } else {
                took = r.tookNanos;
                hits = r.hits;
                for (String s : r.samples) samples.append(s).append("\n---\n");
                note = "index";
            }
        }

        String json = "{\"engine\":\"" + note + "\",\"query\":\"" + esc(q.toString()) + "\","
                + "\"hits\":" + hits + ",\"tookMs\":" + String.format("%.1f", took / 1e6) + ","
                + "\"samples\":\"" + esc(samples.toString()) + "\"}";
        send(ex, 200, json);
    }

    private static void stats(HttpExchange ex) throws IOException {
        String json = "{\"docs\":" + index.docs() + ",\"index\":\"" + index.stats() + "\","
                + "\"dict\":" + index.dictionarySizes() + "}";
        send(ex, 200, json);
    }

    private static void send(HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\t", " ");
    }
}
