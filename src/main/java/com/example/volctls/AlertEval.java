package com.example.volctls;

/**
 * 告警评估 —— 日志服务里那条「查询区间 1 分钟，每 5 分钟评估一次」的规则，到底能捞到多少错误。
 *
 * 三个参数决定一切：
 *   windowSec   查询区间（规则里的「查询最近 N 分钟」）
 *   intervalSec 评估间隔（规则里的「执行频率」）
 *   dedupSec    告警去重（同一规则多久内只发一次）
 *
 * 只要 interval > window，两次评估之间就有一段时间没人看 —— 突发错误正好落在缝里就漏报。
 */
public final class AlertEval {

    public static final class Outcome {
        public int alerts;
        public int burstsDetected;
        public int burstsTotal;
        public int duplicateAlerts;
        public long maxCountInWindow;
        public String toString() {
            return String.format("alerts=%d detected=%d/%d duplicate=%d maxCount=%d",
                    alerts, burstsDetected, burstsTotal, duplicateAlerts, maxCountInWindow);
        }
    }

    /** @param errorTs 所有 ERROR 日志的时间戳（升序） */
    public static Outcome evaluate(long[] errorTs, long dayStart, int bursts,
                                   int windowSec, int intervalSec, int threshold, int dedupSec) {
        Outcome o = new Outcome();
        o.burstsTotal = bursts;
        long dayMs = 86_400_000L;
        long lastAlert = Long.MIN_VALUE / 2;
        boolean[] burstHit = new boolean[bursts];
        int[] burstStart = Bench.BURST_START_SEC;

        // 每个突发是否有告警的窗口和它重叠
        for (long t = dayStart; t <= dayStart + dayMs; t += intervalSec * 1000L) {
            long from = t - windowSec * 1000L;
            int c = countInRange(errorTs, from, t);
            o.maxCountInWindow = Math.max(o.maxCountInWindow, c);
            boolean over = c >= threshold;

            // 这段窗口覆盖到了哪个突发
            int coveredBurst = -1;
            for (int i = 0; i < bursts; i++) {
                long bs = dayStart + burstStart[i] * 1000L;
                long be = bs + Bench.BURST_SECONDS * 1000L;
                if (bs <= t && be >= from) coveredBurst = i;
            }

            if (over && coveredBurst >= 0) burstHit[coveredBurst] = true;

            if (over) {
                if (t - lastAlert < dedupSec * 1000L) {
                    o.duplicateAlerts++;
                } else {
                    o.alerts++;
                    lastAlert = t;
                }
            }
        }
        for (boolean b : burstHit) if (b) o.burstsDetected++;
        return o;
    }

    static int countInRange(long[] sorted, long from, long to) {
        int lo = lowerBound(sorted, from);
        int hi = lowerBound(sorted, to + 1);
        return hi - lo;
    }

    static int lowerBound(long[] a, long key) {
        int lo = 0, hi = a.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (a[mid] < key) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }
}
