package com.example.volctls;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简分词器 —— 对应日志服务控制台里那个「分词符」配置。
 *
 * 默认分词符（火山引擎 TLS 默认值）：空格 制表符 = # / ? : & , ; | " ' ( ) [ ] { } < >
 * 少配一个 / 或 =，这一列就永远搜不出来。这不是 bug，是配置。
 */
public final class Tokenizer {

    public static final String DEFAULT_DELIMS = " \t=#/?:&,.;|\"'()[]{}<>@$";

    private final boolean[] isDelim = new boolean[128];
    private final boolean lowerCase;

    public Tokenizer(String delims, boolean lowerCase) {
        for (int i = 0; i < delims.length(); i++) {
            char c = delims.charAt(i);
            if (c < 128) isDelim[c] = true;
        }
        this.lowerCase = lowerCase;
    }

    public static Tokenizer standard() {
        return new Tokenizer(DEFAULT_DELIMS, true);
    }

    /**
     * @param maxTokens 单值最多切多少刀，防止一坨异常堆栈被切成上千个 token
     */
    public List<String> tokenize(String text, int maxTokens) {
        List<String> out = new ArrayList<>(8);
        if (text == null || text.isEmpty()) return out;
        int start = -1;
        for (int i = 0; i <= text.length(); i++) {
            boolean end = i == text.length();
            char c = end ? ' ' : text.charAt(i);
            boolean cut = end || (c < 128 ? isDelim[c] : false) || c == '\n';
            if (cut) {
                if (start >= 0) {
                    String t = text.substring(start, i);
                    if (lowerCase) t = t.toLowerCase();
                    if (t.length() > 0) out.add(t);
                    start = -1;
                    if (out.size() >= maxTokens) return out;
                }
            } else if (start < 0) {
                start = i;
            }
        }
        return out;
    }

    public List<String> tokenizeQuery(String text) {
        return tokenize(text, 16);
    }

    /** 把 "k=v&k2=v2" 解成顺序 Map */
    public static Map<String, String> parseParams(String rawQuery) {
        Map<String, String> m = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) return m;
        for (String kv : rawQuery.split("&")) {
            int i = kv.indexOf('=');
            if (i <= 0) continue;
            m.put(urlDecode(kv.substring(0, i)), urlDecode(kv.substring(i + 1)));
        }
        return m;
    }

    public static String urlDecode(String s) {
        try {
            return java.net.URLDecoder.decode(s, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return s;
        }
    }
}
