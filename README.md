# volc-tls-log-search

用 Java 把火山引擎日志服务 TLS 的三个核心环节自己实现一遍 —— **采集（多行合并）、索引（分词/字段类型）、检索（倒排 + 全表扫描）** —— 然后拿同一份 300 万条日志，一次只改一个配置，把每个配置的代价量出来。

一句话结论：**日志检索慢，九成不是量太大，是索引没配、或者配了但配错。**

| 场景 | 结果 |
|---|---|
| 全量扫描（单线程 / 8 线程） | **1845.7 ms / 520.6 ms** |
| 配好字段索引，同一句查询 | **3.4 ms**（P50，命中 9,174 条，与扫描结果逐条一致） |
| `uri` 少配一个 `/` 分词符 | 601,400 条 → **0 条**（控制台不报错） |
| `status` 配成文本索引 | `status>=500` **1.5 ms → 1498.3 ms**（静默回落全表扫描） |
| 采集没配行首正则（堆栈被拆行） | 条目 +19.7%，正文 1188 → 132 字符，一条异常要点开 **15 条**日志 |
| `trace_id`（300 万不同值）建索引 | 堆内存 218 MB → **841 MB**，索引文件只 ×1.6 |
| 关键词写成 `*timeout*` | 0.7 ms → **1580.5 ms**（索引直接放弃） |
| 告警「查询 1 分钟 / 每 5 分钟评估」 | 3 次错误突发 **0 次告警** |

## 链路

```
LogGen ──→ raw.log（3,000,000 条业务日志 + 737,533 行堆栈，498 MB）
   │
   ├── Collator(line)  按行切 → entries-line.tsv   3,737,533 条，堆栈各自成条
   └── Collator(merge) 行首正则 ^\d{4}-\d{2}-\d{2}[T ] → entries-merge.tsv  3,000,000 条
                                    │
              ┌─────────────────────┴─────────────────────┐
        ScanEngine（无索引）                      IndexEngine（倒排索引）
        逐行切 10 列 + 条件比对                   field → token → 升序 docId
        1 线程 1845 ms / 8 线程 520 ms           建索引 4.2 s / 127 MB / 查 3.4 ms
                                    │
                              ConsoleApi（18300）
                     /search?engine=scan|index   /stats
```

## 目录

```
src/main/java/com/example/volctls/
  LogGen.java       造一天 300 万条日志：12 个服务、4 种异常、3 次错误突发（10:03 / 15:40 / 21:12）
  Collator.java     采集端多行合并：按行切 vs 按行首时间戳合并
  Tokenizer.java    分词符可配（默认 空格 = # / ? : & , . ; | " ' ( ) [ ] { } < > @ $）
  IndexEngine.java  倒排索引：level/service/status/uri/msg(+堆栈) 五列，ts 数值索引，按偏移懒加载正文
  ScanEngine.java   无索引时的全表扫描，支持按字节区间开多线程
  Query.java        level= / service= / status>= / uri= / msg= / trace= / from,to
  ConsoleApi.java   极简检索接口，索引用不上时自动回落扫描并如实标注
  AlertEval.java    告警评估：查询区间 / 评估间隔 / 阈值 / 去重
  Bench.java        8 组实验一键跑完
```

## 跑起来

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 19)
./bench/bench.sh            # 造数 + 全部实验 + curl 计时，约 1 分钟（N 默认 3000000）
N=200000 ./bench/bench.sh   # 想快点就用小数据

./scripts/start.sh          # 单起检索接口（18300）
curl -s 'http://127.0.0.1:18300/search?engine=index&level=ERROR&service=order&statusMin=500&msg=timeout&limit=1'
curl -s 'http://127.0.0.1:18300/search?engine=scan&level=ERROR&service=order&statusMin=500&msg=timeout&limit=1'
./scripts/stop.sh
```

数据来自 Apple M1 Pro（8 核）/ JDK 19.0.2 / 全部本机回环，日志文件在 page cache 里，所以「全表扫描」这一侧是偏乐观的 —— 真机上冷读还要更慢。绝对值不必照搬，同一台机器上的相对差异可比。

## 三个能直接搬走的结论

1. **索引的收益是数量级的，但前提是每列都配对**。同一份数据、同一句查询，扫描 1845 ms、索引 3.4 ms；只要有一列分词符或类型配错，那一次查询就悄悄退回扫描 —— 而控制台只会告诉你「没有匹配结果」。
2. **采集端的多行合并不是可选项**。少配一个行首正则，19.7% 的日志变成没有 level、没有 trace 的碎片，正文从 1188 字符缩到 132 字符；检索命中数看着一样多，但每一条都得再点开 14 次才能拼出堆栈。
3. **高基数字段别建全文索引**。`trace_id` 建索引后查询是快了，代价是堆内存 218 MB → 841 MB、建索引 +30%，换来的只是一个「本来用精确查询也能秒回」的功能。数值/关键字索引留给低基数列，高基数列用短周期 + 采样。

## 复现口径

- 日志：3,000,000 条业务日志，09:00~22:00 均匀分布，ERROR 占比 2.1%，另有 3 段各 40 秒的错误突发（95% 失败率）。
- 扫描查询：`level=ERROR service=order status>=500 msg=timeout`，命中 9,174 条（索引与扫描结果一致，可交叉验证）。
- 索引：level / service / status / uri / msg（msg 含异常堆栈），时间戳单独建数值索引。
- 告警：基线 46.6 条错误/分钟，阈值 300 条/窗口，突发窗口峰值 1529 条。

## 授权

MIT
