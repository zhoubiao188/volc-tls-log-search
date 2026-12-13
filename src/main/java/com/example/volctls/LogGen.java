package com.example.volctls;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Random;

/**
 * 造一份「一天」的 Java 应用日志。
 *
 * 真日志长这样：一行一条业务日志，异常时后面跟 8~14 行堆栈（这些行没有时间戳）。
 * 这里按同样的形状写，方便后面用「按行切」和「按行首时间戳切」两种采集方式对比。
 *
 * 用法：LogGen <输出文件> <条数> [seed]
 */
public final class LogGen {

    private static final String[] SERVICES = {
            "order", "pay", "item", "search", "cart", "user",
            "inventory", "coupon", "review", "notify", "auth", "gateway"
    };
    // 累加权重，order 最多，gateway 最少
    private static final int[] SERVICE_CUM = {22, 36, 52, 64, 72, 82, 88, 92, 95, 97, 99, 100};

    private static final String[] URIS = {
            "/api/order/create", "/api/order/detail", "/api/order/cancel", "/api/order/list",
            "/api/pay/prepay", "/api/pay/callback", "/api/pay/query",
            "/api/item/detail", "/api/item/list", "/api/item/stock",
            "/api/search/query", "/api/search/suggest",
            "/api/cart/add", "/api/cart/list", "/api/cart/clear",
            "/api/user/profile", "/api/user/login", "/api/user/logout",
            "/api/inventory/deduct", "/api/inventory/rollback",
            "/api/coupon/receive", "/api/coupon/use",
            "/internal/health", "/internal/metrics"
    };

    private static final String[] MSG_INFO = {
            "request handled", "order created", "item fetched from cache",
            "payment prepay returned", "search executed", "cart updated",
            "user profile loaded", "stock locked", "coupon validated",
            "upstream responded", "db query finished"
    };
    // 含 "timeout" 的告警文案，占比很小，用来做关键词检索
    private static final String[] MSG_WARN = {
            "upstream timeout, retrying", "db connection wait timeout",
            "redis timeout on GET", "downstream read timeout after 3000ms",
            "slow query detected", "rate limit near threshold"
    };
    private static final String[] EXCEPTIONS = {
            "java.net.SocketTimeoutException",
            "java.sql.SQLException",
            "java.util.concurrent.TimeoutException",
            "org.springframework.dao.DeadlockLoserDataAccessException"
    };
    private static final String[] STACK_TAIL = {
            "com.example.order.OrderClient.call(OrderClient.java:88)",
            "com.example.order.OrderService.create(OrderService.java:142)",
            "com.example.order.OrderController.submit(OrderController.java:57)",
            "org.springframework.web.servlet.DispatcherServlet.doDispatch(DispatcherServlet.java:1067)",
            "org.springframework.web.servlet.FilterChain.doFilter(FilterChain.java:180)",
            "org.apache.tomcat.util.threads.TaskThread$WrappingRunnable.run(TaskThread.java:61)",
            "java.base/java.lang.Thread.run(Thread.java:833)"
    };

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    // 三次错误突发（UTC 当天第几秒开始，持续几秒），用来做告警窗口实验
    private static final int[] BURST_START = {603 * 60 + 5, 940 * 60 + 12, 1272 * 60 + 30};
    private static final int BURST_SECONDS = 40;

    public static void main(String[] args) throws Exception {
        Path out = Path.of(args.length > 0 ? args[0] : "data/raw.log");
        int n = args.length > 1 ? Integer.parseInt(args[1]) : 3_000_000;
        long seed = args.length > 2 ? Long.parseLong(args[2]) : 20261213L;

        if (Files.exists(out)) {
            System.out.println("already exists, skip: " + out + " (" + Files.size(out) / 1024 / 1024 + " MB)");
            return;
        }
        Files.createDirectories(out.getParent());

        Random r = new Random(seed);
        long dayStart = Instant.parse("2026-12-13T00:00:00Z").toEpochMilli();
        long dayMs = 86_400_000L;
        double step = (double) dayMs / n;

        long lines = 0, entries = 0, errors = 0, timeouts = 0;
        try (BufferedWriter w = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(out.toFile()), StandardCharsets.UTF_8), 1 << 20)) {

            for (int i = 0; i < n; i++) {
                long ts = dayStart + (long) (i * step) + (long) (r.nextDouble() * step);
                if (ts >= dayStart + dayMs) ts = dayStart + dayMs - 1;
                Instant ins = Instant.ofEpochMilli(ts);
                String tsStr = TS.format(ins);

                int secOfDay = (int) ((ts - dayStart) / 1000);
                boolean inBurst = isInBurst(secOfDay);
                boolean isError = inBurst ? r.nextDouble() < 0.95 : r.nextDouble() < 0.021;

                String svc = pickService(r);
                String uri = pickUri(r, svc);
                String trace = hex(r, 16);
                String ip = "10." + (10 + r.nextInt(20)) + "." + r.nextInt(256) + "." + (1 + r.nextInt(254));
                int cost = isError ? 2000 + r.nextInt(5000) : 3 + r.nextInt(120);

                String level, msg;
                int status;
                if (isError) {
                    level = r.nextDouble() < 0.06 ? "FATAL" : "ERROR";
                    status = switch (r.nextInt(3)) { case 0 -> 500; case 1 -> 502; default -> 504; };
                    msg = MSG_WARN[r.nextInt(MSG_WARN.length)];
                    errors++;
                    if (msg.contains("timeout")) timeouts++;
                } else if (r.nextDouble() < 0.07) {
                    level = "WARN";
                    status = r.nextBoolean() ? 429 : 499;
                    msg = MSG_WARN[r.nextInt(MSG_WARN.length)];
                    if (msg.contains("timeout")) timeouts++;
                } else {
                    level = "INFO";
                    status = 200;
                    msg = MSG_INFO[r.nextInt(MSG_INFO.length)];
                }

                String line = tsStr + " level=" + level + " service=" + svc + " status=" + status
                        + " cost=" + cost + " trace=" + trace + " uri=" + uri + " ip=" + ip
                        + " msg=\"" + msg + "\"";
                w.write(line);
                w.write('\n');
                lines++;
                entries++;

                if (isError) {
                    String ex = EXCEPTIONS[r.nextInt(EXCEPTIONS.length)];
                    int depth = 6 + r.nextInt(8);
                    w.write(ex + ": " + (msg.contains("timeout") ? "Read timed out" : "operation failed") + "\n");
                    lines++;
                    for (int d = 0; d < depth; d++) {
                        w.write("\tat " + STACK_TAIL[d % STACK_TAIL.length] + "\n");
                        lines++;
                    }
                    if (r.nextBoolean()) {
                        w.write("Caused by: " + EXCEPTIONS[r.nextInt(EXCEPTIONS.length)] + ": connection reset\n");
                        lines++;
                    }
                }
            }
        }

        System.out.printf("logical entries = %,d%n", entries);
        System.out.printf("physical lines  = %,d  (+%,d stack lines)%n", lines, lines - entries);
        System.out.printf("errors          = %,d  (含 timeout 文案 %,d)%n", errors, timeouts);
        System.out.printf("file            = %s (%d MB)%n", out, Files.size(out) / 1024 / 1024);
    }

    private static boolean isInBurst(int secOfDay) {
        for (int s : BURST_START) if (secOfDay >= s && secOfDay < s + BURST_SECONDS) return true;
        return false;
    }

    private static String pickService(Random r) {
        int x = r.nextInt(100);
        for (int i = 0; i < SERVICE_CUM.length; i++) if (x < SERVICE_CUM[i]) return SERVICES[i];
        return SERVICES[0];
    }

    private static String pickUri(Random r, String svc) {
        // 有一半概率挑到跟 service 对应的 uri，保证两者有相关性（贴近真实）
        if (r.nextBoolean()) {
            for (String u : URIS) if (u.startsWith("/api/" + svc)) return u;
        }
        return URIS[r.nextInt(URIS.length)];
    }

    private static String hex(Random r, int n) {
        char[] c = new char[n];
        for (int i = 0; i < n; i++) c[i] = "0123456789abcdef".charAt(r.nextInt(16));
        return new String(c);
    }
}
