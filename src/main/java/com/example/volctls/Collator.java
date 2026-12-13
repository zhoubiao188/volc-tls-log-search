package com.example.volctls;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * 日志采集端的「多行合并」。
 *
 * 两种模式：
 *   line  —— 采集配置没写行首正则，读到什么切什么，一行就是一条日志（Java 堆栈被拆成 N 条）
 *   merge —— 配置了行首正则 ^\d{4}-\d{2}-\d{2}[T ]，只有匹配的行才算新日志，其余行拼到上一条的 stack
 *
 * 输出统一的 TSV：
 *   ts \t level \t service \t status \t cost \t trace \t uri \t ip \t msg \t stack
 * stack 里的换行写成 \n 两个字符，读取时再还原。
 */
public final class Collator {

    static final Pattern LINE_START = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}");

    public static final int C_TS = 0, C_LEVEL = 1, C_SERVICE = 2, C_STATUS = 3, C_COST = 4,
            C_TRACE = 5, C_URI = 6, C_IP = 7, C_MSG = 8, C_STACK = 9, COLS = 10;

    public static void main(String[] args) throws Exception {
        Path raw = Path.of(args.length > 0 ? args[0] : "data/raw.log");
        Path out = Path.of(args.length > 1 ? args[1] : "data/entries.tsv");
        String mode = args.length > 2 ? args[2] : "merge";
        System.out.println(run(raw, out, mode));
    }

    public static String run(Path raw, Path out, String mode) throws IOException {
        if (Files.exists(out)) {
            return "skip, exists: " + out + " (" + Files.size(out) / 1024 / 1024 + " MB)";
        }
        Files.createDirectories(out.getParent());
        boolean merge = "merge".equalsIgnoreCase(mode);

        long rawLines = 0, entries = 0, merged = 0, withStack = 0, orphans = 0;
        long stackChars = 0;

        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(new FileInputStream(raw.toFile()), StandardCharsets.UTF_8), 1 << 20);
             BufferedWriter w = new BufferedWriter(
                     new OutputStreamWriter(new FileOutputStream(out.toFile()), StandardCharsets.UTF_8), 1 << 20)) {

            StringBuilder pending = null;   // merge 模式下当前这条日志的 stack
            String[] pendingFields = null;

            String line;
            while ((line = r.readLine()) != null) {
                rawLines++;
                boolean isStart = LINE_START.matcher(line).lookingAt();

                if (!merge) {
                    // 按行切：任何一行都是独立一条
                    String[] f = isStart ? parse(line) : continuation(line);
                    write(w, f);
                    entries++;
                    if (f[C_LEVEL].equals("ERROR") || f[C_LEVEL].equals("FATAL")) withStack++;
                    if (!isStart) orphans++;
                    continue;
                }

                if (isStart) {
                    if (pending != null) {
                        pendingFields[C_STACK] = pending.toString();
                        stackChars += pending.length();
                        w.write(join(pendingFields));
                        w.write('\n');
                    }
                    pendingFields = parse(line);
                    pending = new StringBuilder();
                    entries++;
                    if (!pendingFields[C_LEVEL].equals("ERROR") && !pendingFields[C_LEVEL].equals("FATAL")) {
                        // 非错误日志没有堆栈，直接落盘，省一次拼接
                        pendingFields[C_STACK] = "";
                        w.write(join(pendingFields));
                        w.write('\n');
                        pendingFields = null;
                        pending = null;
                    }
                } else {
                    if (pending == null) {
                        // 文件开头的孤儿行（比如上一轮滚动尾巴），塞一条占位日志
                        String[] f = continuation(line);
                        write(w, f);
                        entries++;
                        orphans++;
                    } else {
                        if (pending.length() > 0) pending.append("\\n");
                        pending.append(line.replace('\t', ' '));
                        merged++;
                    }
                }
            }
            if (pendingFields != null) {
                pendingFields[C_STACK] = pending.toString();
                stackChars += pending.length();
                w.write(join(pendingFields));
                w.write('\n');
            }
        }

        return String.format(
                "mode=%s  rawLines=%,d  entries=%,d  stackLinesMerged=%,d  orphanLines=%,d  stackChars=%,d  out=%s (%d MB)%n",
                mode, rawLines, entries, merged, orphans, stackChars, out, Files.size(out) / 1024 / 1024);
    }

    /** 解析一行「正常」业务日志。格式固定，用 indexOf 找 key，比正则快一个量级。 */
    static String[] parse(String line) {
        String[] f = new String[COLS];
        f[C_TS] = line.substring(0, 24);
        f[C_LEVEL] = value(line, "level=", 12);
        f[C_SERVICE] = value(line, "service=", 24);
        f[C_STATUS] = value(line, "status=", 12);
        f[C_COST] = value(line, "cost=", 12);
        f[C_TRACE] = value(line, "trace=", 24);
        f[C_URI] = value(line, "uri=", 64);
        f[C_IP] = value(line, "ip=", 20);
        int mi = line.indexOf("msg=\"");
        f[C_MSG] = mi < 0 ? "" : line.substring(mi + 5, Math.max(mi + 5, line.length() - 1));
        f[C_STACK] = "";
        return f;
    }

    /** 堆栈行：没有字段可解析，整行进 stack，level 标成 UNKNOWN 以便统计 */
    static String[] continuation(String line) {
        String[] f = new String[COLS];
        f[C_TS] = "";
        f[C_LEVEL] = "UNKNOWN";
        for (int i = 2; i < COLS; i++) f[i] = "";
        f[C_MSG] = trim(line);
        f[C_STACK] = line.replace('\t', ' ');
        return f;
    }

    private static String trim(String s) {
        return s.length() > 120 ? s.substring(0, 120) : s;
    }

    /** 从 "key=value " 里取 value，遇到空格/字段结束即止 */
    private static String value(String line, String key, int maxLen) {
        int i = line.indexOf(key);
        if (i < 0) return "";
        int s = i + key.length();
        int e = s;
        while (e < line.length() && e - s < maxLen) {
            char c = line.charAt(e);
            if (c == ' ' || c == '\t') break;
            e++;
        }
        return line.substring(s, e);
    }

    private static String join(String[] f) {
        StringBuilder sb = new StringBuilder(256);
        for (int i = 0; i < COLS; i++) {
            if (i > 0) sb.append('\t');
            sb.append(f[i] == null ? "" : f[i]);
        }
        return sb.toString();
    }

    private static void write(BufferedWriter w, String[] f) throws IOException {
        w.write(join(f));
        w.write('\n');
    }
}
