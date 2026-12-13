package com.example.volctls;

import java.util.Map;

/**
 * 一条查询。字段跟日志服务控制台的检索语句一一对应：
 *   level=ERROR | service=order | status>=500 | uri=/api/order | msg=timeout | trace=abc | from=..&to=..
 */
public final class Query {
    public String level;      // 精确
    public String service;    // 精确
    public int statusMin = -1;
    public int statusEq = -1;
    public String uri;        // 前缀（用户写 /api/order 期望匹配 /api/order/create）
    public String msg;        // 关键词
    public String trace;      // 精确
    public long fromTs = Long.MIN_VALUE;
    public long toTs = Long.MAX_VALUE;
    public int limit = 20;
    /** 前后缀通配（*timeout*），索引帮不上忙，只能回落全量扫描 */
    public boolean leadingWildcard;
    /** 原始关键词（保留 * 号，用于展示） */
    public String msgRaw;

    public static Query from(Map<String, String> p) {
        Query q = new Query();
        q.level = blankToNull(p.get("level"));
        q.service = blankToNull(p.get("service"));
        q.uri = blankToNull(p.get("uri"));
        q.msgRaw = blankToNull(p.get("msg"));
        q.trace = blankToNull(p.get("trace"));
        String sm = p.get("statusMin");
        if (sm != null && !sm.isBlank()) q.statusMin = Integer.parseInt(sm.trim());
        String se = p.get("status");
        if (se != null && !se.isBlank()) q.statusEq = Integer.parseInt(se.trim());
        String from = p.get("from"), to = p.get("to");
        if (from != null && !from.isBlank()) q.fromTs = Long.parseLong(from);
        if (to != null && !to.isBlank()) q.toTs = Long.parseLong(to);
        String l = p.get("limit");
        if (l != null && !l.isBlank()) q.limit = Integer.parseInt(l);
        if (q.msgRaw != null) {
            if (q.msgRaw.startsWith("*") || q.msgRaw.endsWith("*")) q.leadingWildcard = q.msgRaw.startsWith("*");
            q.msg = q.msgRaw.replace("*", "");
        }
        return q;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        if (level != null) sb.append("level=").append(level).append(' ');
        if (service != null) sb.append("service=").append(service).append(' ');
        if (statusMin > 0) sb.append("status>=").append(statusMin).append(' ');
        if (statusEq > 0) sb.append("status=").append(statusEq).append(' ');
        if (uri != null) sb.append("uri=").append(uri).append(' ');
        if (msgRaw != null) sb.append("msg=").append(msgRaw).append(' ');
        if (trace != null) sb.append("trace=").append(trace).append(' ');
        if (fromTs != Long.MIN_VALUE || toTs != Long.MAX_VALUE) sb.append("[ts range] ");
        return sb.toString().trim();
    }
}
