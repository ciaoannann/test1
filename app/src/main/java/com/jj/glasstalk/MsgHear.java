package com.jj.glasstalk;

import java.util.ArrayList;
import java.util.List;

/**
 * 0.99.43：把他剛講的話一段一段收好，給 MsgSlots 看。新的泡泡由 BubbleWatch 認，這裡補兩件它不管的事：
 * 一、同一顆泡泡後來變長（他停一下又接著講，Claude 有時候寫在同一顆裡）；二、「傳訊息」那一句之前講的不算。
 * 不碰 Android，可以在電腦上測。
 */
final class MsgHear {
    static final class Seen { String text; final long at; Seen(String t, long a) { text = t; at = a; } }

    private final ArrayList<Seen> recent = new ArrayList<>();
    private Seen first;            // 從哪一段開始算（含）
    private boolean open;
    private String lastUser = "";
    /** 這次新的或變長的那一段。 */
    Seen changed;

    private static String core(String t) { return t.trim().replaceAll("[\\s，,、。.！!？?]+$", ""); }

    /** users＝畫面上他的泡泡，由上往下。atEnd＝對不上之前的畫面，可是對話停在最底、視窗也開著：最後一顆不一樣就當成新的。回傳有沒有變。 */
    boolean feed(long now, boolean aligned, List<String> fresh, List<String> users, boolean atEnd) {
        changed = null;
        for (String f : fresh) {
            Seen g = null;
            for (int i = recent.size() - 1; i >= Math.max(0, recent.size() - 3); i--) {
                Seen s = recent.get(i); String c = core(s.text);
                if (c.length() < 2 || users.contains(s.text)) continue;
                // 變長了；或同一顆的字後來被改過（語音先寫一個大概，再改成對的）
                if ((f.length() > s.text.length() && f.startsWith(c)) || (now - s.at < 15_000L && far(c, core(f)) * 3 <= Math.max(c.length(), core(f).length()))) { g = s; break; }
            }
            if (g != null) g.text = f; else { g = new Seen(f, now); recent.add(g); }
            changed = g;
        }
        for (int i = recent.size() - 1; i >= Math.max(0, recent.size() - 6); i--) {
            Seen s = recent.get(i); String c = core(s.text);
            if (c.length() < 2 || users.contains(s.text)) continue;
            for (int k = users.size() - 1; k >= 0; k--) {
                String u = users.get(k);
                if (u.length() <= s.text.length() || !u.startsWith(c) || has(u)) continue;
                s.text = u; changed = s; break;
            }
        }
        String last = users.isEmpty() ? "" : users.get(users.size() - 1);
        if (!aligned && open && atEnd && !last.isEmpty() && !last.equals(lastUser) && !has(last)) { changed = new Seen(last, now); recent.add(changed); }
        if (!last.isEmpty()) lastUser = last;
        while (recent.size() > 40 || (!open && !recent.isEmpty() && now - recent.get(0).at > 90_000L)) { if (recent.get(0) == first) break; recent.remove(0); }
        return changed != null;
    }

    private static int far(String a, String b) {
        int[] p = new int[b.length() + 1];
        for (int i = 0; i < p.length; i++) p[i] = i;
        for (int i = 1; i <= a.length(); i++) {
            int[] q = new int[b.length() + 1]; q[0] = i;
            for (int k = 1; k <= b.length(); k++) q[k] = Math.min(Math.min(p[k] + 1, q[k - 1] + 1), p[k - 1] + (a.charAt(i - 1) == b.charAt(k - 1) ? 0 : 1));
            p = q;
        }
        return p[b.length()];
    }

    private boolean has(String t) { for (Seen s : recent) if (s.text.equals(t)) return true; return false; }

    /** 開始收。往回找最近那一句「傳訊息」（edit＝「改成」）；找不到就從現在開始，之前講的都不算。since＝那句口令是什麼時候聽到的。 */
    void open(long since, boolean edit) {
        open = true; first = null; none = recent.size();
        for (int i = recent.size() - 1; i >= 0; i--) {
            Seen s = recent.get(i);
            if (s.at < since - 6_000L) break;
            if (edit ? MsgSlots.isEdit(s.text) : MsgSlots.isStart(s.text)) { first = s; return; }
        }
    }
    void openAt(Seen s) { open = true; first = s; }
    private int none;
    void close() { open = false; first = null; }

    List<String> items() {
        ArrayList<String> o = new ArrayList<>();
        int from = first == null ? Math.min(none, recent.size()) : recent.indexOf(first);
        for (int i = Math.max(0, from); i < recent.size(); i++) o.add(recent.get(i).text);
        return o;
    }
}
