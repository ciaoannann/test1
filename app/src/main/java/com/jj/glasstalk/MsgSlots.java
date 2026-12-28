package com.jj.glasstalk;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 0.99.43（JJ 12-28 16:45「先把 Messenger 做起來吧」）：說了「傳訊息」以後，從他講的話裡找出用什麼傳、傳給誰、說什麼。
 * 一句講完、分好幾句講、順序不一樣都可以。內容除了簡體轉繁體、拿掉句尾的逗號句號，一個字都不改。
 * 不碰 Android，可以在電腦上測（/home/claude/slots/T.java）。
 */
final class MsgSlots {
    String app, who, text;
    /** 有講「說」「內容」這類的字，不是猜的。 */
    boolean said;
    /** 有講「訊息」或用什麼傳。 */
    boolean named;

    boolean full() { return who != null && text != null; }

    private static final int F = Pattern.CASE_INSENSITIVE | Pattern.DOTALL;
    private static final String GAP = "[\\s，,、。.：:！!]*";
    private static final Pattern PRE = Pattern.compile("^(?:嗯|呃|啊|欸|誒|哎|喔|哦|好的?|那個?|然後呢?|就是|我要|我想要?|我想說|幫我|麻煩你?|請你?|先)" + GAP, F);
    private static final Pattern CMD = Pattern.compile("^(?:傳|發)(?:一?個|則)?(?:訊息|信息|簡訊|訊(?!息))(?!\\s*給)" + GAP, F);
    private static final Pattern APP = Pattern.compile("^(?:用|拿)?\\s*(?:臉書的?|facebook的?|fb的?)?\\s*(messenger|messager|massenger|mesenger|messengers|line|賴|微信|wechat|簡訊|telegram|instagram|ig|whatsapp)(?![a-z])\\s*(?:來|去)?\\s*(?:(?:傳|發|送)(?:一?個|則)?(?:訊息|信息)?(?!\\s*給))?" + GAP, F);
    private static final String NAME = "([A-Za-z][A-Za-z .'\\-]{0,30}|[^\\s，,。.：:！!？?、]{1,12}?)";
    private static final String STOP = "(?=\\s*(?:[，,。.：:！!？?、]|說|講|寫|跟他|跟她|告訴|內容|訊息|$))";
    private static final Pattern WHO = Pattern.compile("^(?:要)?(?:傳|發|寄|送)?(?:一?個|則)?(訊息|信息|簡訊|訊)?\\s*(?:傳|發)?給\\s*" + NAME + STOP + GAP, F);
    private static final Pattern TO = Pattern.compile("^(?:要)?跟\\s*" + NAME + "\\s*(?=說|講)", F);
    private static final Pattern SAY = Pattern.compile("^(?:然後|那|就)?(?:跟他|跟她|告訴他|告訴她)?" + GAP + "(?:(?:(?:說|傳|寫)的)?(?:訊息)?內容(?:就?是|寫|說)?|訊息(?:就?是|寫)|說|寫|講)\\s*[：:，,、]*\\s*(.*)$", F);
    private static final Pattern TAIL = Pattern.compile("^(.+?)[\\s，,。.！!]+(?:然後)?(?:傳|發|送)(?:訊息|信息|簡訊|訊)?給\\s*" + NAME + GAP + "$", F);
    private static final Pattern EDIT = Pattern.compile("^(?:不對|不是|不要這樣)?" + GAP + "(?:把)?(?:內容|訊息|字)?(?:改成|改為|改为|換成|换成|改一下)" + GAP, F);
    private static final Pattern NOBODY = Pattern.compile("^(?:他|她|它|你|我|你們|我們|他們|她們|誰|誰呢|什麼人|別人|人家|大家)$");
    private static final Pattern FILL = Pattern.compile("^(?:嗯+|呃+|啊+|喔|哦|好|好的|等一下|等等|等我一下|我想一下|那個|對|對啊|是|就是)$");

    static boolean isEdit(String raw) { return EDIT.matcher(Hant.conv(raw.trim())).find(); }
    private static final Pattern START = Pattern.compile("^(?:傳|發)(?:一?個|則)?(?:訊息|信息|簡訊|訊(?!息))", F);
    /** 開頭就是「傳訊息」（後面有沒有接著講都算）。 */
    static boolean isStart(String raw) { return START.matcher(strip(Hant.conv(raw.trim()))).find(); }
    static boolean isCommand(String raw) {
        String t = strip(Hant.conv(raw.trim()));
        return Pattern.compile("^(?:傳|發)(?:一?個|則)?(?:訊息|信息|簡訊|訊(?!息))" + GAP + "$", F).matcher(t).find();
    }

    private static String strip(String t) {
        for (int i = 0; i < 6; i++) { Matcher m = PRE.matcher(t); if (!m.find() || m.end() == 0) break; t = t.substring(m.end()); }
        return t;
    }

    private static String name(String n) {
        n = n.trim();
        String s = n.replaceAll("(?:好了|好嗎|吧|啦|喔|哦|嘛)$", "");
        if (s.length() >= 2) n = s;
        return n.isEmpty() || NOBODY.matcher(n).matches() ? null : n;
    }

    /** 語音打的字，一段話最後常常多一個逗號或句號，那不是他講的。中間的標點不動。 */
    static String clean(String t) {
        t = t.trim().replaceAll("[\\s，,、]+$", "");
        if (t.endsWith("。") || (t.endsWith(".") && !t.endsWith(".."))) t = t.substring(0, t.length() - 1);
        t = t.replaceAll("^[\\s，,、。：:]+", "").trim();
        return t.replaceAll("[\\s，,、。.：:！!？?]", "").isEmpty() ? "" : t;
    }

    /** items＝說了「傳訊息」以後他講的每一段，照順序。 */
    static MsgSlots read(List<String> items) { return read(items, null, null); }

    /** who0、text0＝本來那一份（說「改成」的時候）。 */
    static MsgSlots read(List<String> items, String who0, String text0) {
        MsgSlots r = new MsgSlots();
        boolean edit = who0 != null || text0 != null;
        r.who = who0;
        StringBuilder body = null;
        boolean appLast = false, started = !edit;
        for (String raw : items) {
            String t = Hant.conv(raw.trim());
            if (t.isEmpty()) continue;
            boolean mark = false, appNow = false, whoNow = false;
            t = strip(t);
            if (edit) { Matcher m = EDIT.matcher(t); if (m.find()) { t = t.substring(m.end()); mark = true; body = null; started = true; } }
            if (!started) continue;      // 說「改成」以前講的不算
            for (int i = 0; i < 4; i++) {
                String was = t;
                Matcher m = CMD.matcher(t);
                if (m.find()) { t = strip(t.substring(m.end())); r.named = true; }
                m = APP.matcher(t);
                if (m.find()) { r.app = m.group(1).toLowerCase(java.util.Locale.ROOT); r.named = true; appNow = true; t = strip(t.substring(m.end())); }
                m = WHO.matcher(t);
                if (m.find()) {
                    String n = name(m.group(2));
                    if (n != null) { r.who = n; whoNow = true; if (m.group(1) != null) r.named = true; }
                    t = t.substring(m.end());
                } else {
                    m = TO.matcher(t);
                    if (m.find()) { String n = name(m.group(1)); if (n != null) { r.who = n; whoNow = true; } t = t.substring(m.end()); }
                }
                if (t.equals(was)) break;
            }
            if (clean(t).isEmpty()) { appLast = appNow && !whoNow; continue; }
            Matcher s = SAY.matcher(t);
            if (s.find()) {
                r.said = true;
                body = new StringBuilder(s.group(1));
                if (r.who == null || !whoNow) tail(r, body);
            } else if (mark || whoNow) {
                body = new StringBuilder(t);
            } else if (FILL.matcher(clean(t)).matches()) {
                continue;
            } else if (body != null && !clean(body.toString()).isEmpty()) {
                if (r.who == null && clean(t).length() <= 12) r.who = name(clean(t));      // 內容先講了，問他傳給誰
                else { StringBuilder b = new StringBuilder(body).append(t); body = b; tail(r, body); }
            } else if (r.who != null) {
                body = new StringBuilder(t);                                                // 傳給誰講了，問他說什麼
            } else if (appLast && clean(t).length() <= 12) {
                r.who = name(clean(t));                                                     // 「Messenger」「沃克」一個一個答
            }
            appLast = appNow && !whoNow;
        }
        if (body != null) { String c = clean(body.toString()); r.text = c.isEmpty() ? null : c; }
        else if (edit) r.text = text0;
        return r;
    }

    private static void tail(MsgSlots r, StringBuilder body) {
        if (r.who != null) return;
        Matcher m = TAIL.matcher(body);
        if (!m.find()) return;
        String n = name(m.group(2));
        if (n == null) return;
        r.who = n;
        String b = m.group(1);
        body.setLength(0); body.append(b);
    }

    private MsgSlots() {}
}
