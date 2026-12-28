package com.jj.glasstalk;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;

/**
 * 0.99.43：簡體轉繁體，只換字形，不換用詞（「信息」還是「信息」）。照詞轉，不是一個字一個字轉：老板→老闆、頭发→頭髮、一只→一隻。
 * 詞表是 OpenCC 的 STCharacters、STPhrases、TWVariants（Apache License 2.0，https://github.com/BYVoid/OpenCC），合成 assets/hant.txt；
 * 「台」照台灣平常的寫法留著。JJ 兩天講的 652 句跟 OpenCC 本尊比過，一句都沒有不一樣。
 * 不碰 Android，可以在電腦上測。
 */
final class Hant {
    private static HashMap<Character, Character> one;
    private static HashSet<Character> simp;
    private static volatile String[] key;
    private static String[] val;
    private static int longest;

    static boolean ready() { return key != null; }

    static synchronized void load(InputStream in) throws java.io.IOException {
        if (key != null) return;
        HashMap<Character, Character> o = new HashMap<>();
        HashSet<Character> s = new HashSet<>();
        ArrayList<String> k = new ArrayList<>(50000), v = new ArrayList<>(50000);
        int max = 1;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String l; boolean words = false;
            while ((l = r.readLine()) != null) {
                if (l.equals("#")) { words = true; continue; }
                if (!words) {
                    if (l.length() < 2 || Character.isSurrogate(l.charAt(0)) || Character.isSurrogate(l.charAt(1))) continue;
                    o.put(l.charAt(0), l.charAt(1));
                    if (l.endsWith("!")) s.add(l.charAt(0));
                } else {
                    int t = l.indexOf('\t');
                    if (t <= 0) continue;
                    k.add(l.substring(0, t)); v.add(l.substring(t + 1)); max = Math.max(max, t);
                }
            }
        }
        // 二分搜尋要照 Java 自己的順序排
        Integer[] ix = new Integer[k.size()];
        for (int i = 0; i < ix.length; i++) ix[i] = i;
        java.util.Arrays.sort(ix, (a, b) -> k.get(a).compareTo(k.get(b)));
        String[] kk = new String[ix.length], vv = new String[ix.length];
        for (int i = 0; i < ix.length; i++) { kk[i] = k.get(ix[i]); vv[i] = v.get(ix[i]); }
        one = o; simp = s; val = vv; longest = max; key = kk;
    }

    /** 沒有簡體才有的字，就是本來就繁體，一個字都不動。 */
    static String conv(String t) {
        if (key == null) return t;
        boolean has = false;
        for (int i = 0; i < t.length(); i++) if (simp.contains(t.charAt(i))) { has = true; break; }
        if (!has) return t;
        StringBuilder b = new StringBuilder();
        int i = 0;
        outer:
        while (i < t.length()) {
            for (int n = Math.min(longest, t.length() - i); n > 1; n--) {
                int at = java.util.Arrays.binarySearch(key, t.substring(i, i + n));
                if (at >= 0) { b.append(val[at]); i += n; continue outer; }
            }
            char c = t.charAt(i++);
            Character h = one.get(c);
            b.append(h == null ? c : h);
        }
        return b.toString();
    }

    private Hant() {}
}
