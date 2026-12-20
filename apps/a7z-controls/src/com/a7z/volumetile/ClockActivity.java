package com.a7z.volumetile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A7Z clock: CPU speed limits for the two core groups (small cores 0-5 share one clock, big cores 6-7 another).
 * The faster steps are locked "turbo" steps in the device tree (patches OC1/OC3); the a7z_hdmi system service sets
 * persist.log.tag.A7ZCL / A7ZCB on request (log tag A7ZHDMI: "cpu SMALL BIG", "cpustat") and init writes the
 * limits. The service publishes settings global a7z_cpu =
 * "cur0 cur6 max0 max6 tempC;steps0;steps6;N:busy,total ..." (kHz, /proc/stat jiffies per core).
 * Three editable profiles (name, small limit, big limit) are kept in shared preferences.
 * The stability test pins one worker to each core, checks every result and lowers the group of a core that
 * gives a wrong result by one step. It stops at 95 C. If the app dies during a test (a crash from a bad core),
 * both groups are lowered one step the next time the screen opens.
 */
public class ClockActivity extends Activity {
    static final String TAG = "A7ZHDMI";
    static final int STOCK_SMALL = 1794000, STOCK_BIG = 2002000, STOP_TEMP = 95;
    static final int BG = 0xFF0E1014, CARD = 0xFF181B22, CARD2 = 0xFF20242D, TEXT = 0xFFE8EAED, SUB = 0xFF8C93A0,
            SMALL = 0xFF4FC3F7, BIG = 0xFFB388FF, GOOD = 0xFF69F0AE, WARN = 0xFFFFD740, BAD = 0xFFFF5252;
    static final String[] DEF_NAME = {"Max", "Stock", "Balanced"};
    static final int[] DEF_S = {2106000, 1794000, 2002000}, DEF_B = {2418000, 2002000, 2392000};

    private final Handler h = new Handler();
    private float dp;
    private SharedPreferences prefs;
    private Gauge gauge;
    private Cores cores;
    private TextView smallMhz, smallSub, bigMhz, bigSub, testStatus, testBtn, testBtn2;
    private LinearLayout profileRow;
    private int[] steps0 = new int[0], steps6 = new int[0];
    private int cur0, cur6, max0, max6;
    private double temp;
    private long[] prevBusy = new long[8], prevTotal = new long[8];
    private volatile boolean testing;
    private final long[] runs = new long[8], errors = new long[8];
    private long testEnd;
    private boolean crashed;
    private String testNote = "";

    // ------------------------------------------------------------------ layout
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (getActionBar() != null) getActionBar().hide();
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        dp = getResources().getDisplayMetrics().density;
        prefs = getSharedPreferences("clock", MODE_PRIVATE);
        crashed = prefs.getBoolean("test_on", false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = px(24);
        root.setPadding(p, p, p - px(16), p);
        root.setBackgroundColor(BG);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.addView(text("A7Z Clock", 30, TEXT, true));
        head.addView(text("Allwinner A733  ·  6 × Cortex-A55 (small)  +  2 × Cortex-A76 (big)  ·  max 1.15 V", 14, SUB, false));
        root.addView(head);

        // row 1: temperature, small cluster, big cluster
        LinearLayout r1 = row();
        gauge = new Gauge(this);
        LinearLayout gCard = card();
        gCard.addView(label("TEMPERATURE"));
        gCard.addView(gauge, new LinearLayout.LayoutParams(-1, px(250)));
        r1.addView(gCard, weight(1.2f));

        LinearLayout sCard = card();
        sCard.addView(label("SMALL CORES  ·  0–5"));
        smallMhz = text("—", 56, SMALL, true); sCard.addView(smallMhz);
        smallSub = text("", 15, SUB, false); sCard.addView(smallSub);
        sCard.addView(hint("Tap to pick a speed"));
        sCard.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { pick(true); } });
        r1.addView(sCard, weight(1));

        LinearLayout bCard = card();
        bCard.addView(label("BIG CORES  ·  6–7"));
        bigMhz = text("—", 56, BIG, true); bCard.addView(bigMhz);
        bigSub = text("", 15, SUB, false); bCard.addView(bigSub);
        bCard.addView(hint("Tap to pick a speed"));
        bCard.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { pick(false); } });
        r1.addView(bCard, weight(1));
        root.addView(r1);

        // row 2: per-core load
        LinearLayout cCard = card();
        cCard.addView(label("CORE LOAD"));
        cores = new Cores(this);
        cCard.addView(cores, new LinearLayout.LayoutParams(-1, px(230)));
        root.addView(cCard, top(new LinearLayout.LayoutParams(-1, -2)));

        // row 3: profiles
        TextView pl = label("PROFILES  ·  tap to apply, ✎ to edit");
        pl.setPadding(px(4), px(20), 0, px(8));
        root.addView(pl);
        profileRow = row();
        root.addView(profileRow);

        // row 4: stability test
        LinearLayout tCard = card();
        tCard.addView(label("STABILITY TEST"));
        LinearLayout tb = new LinearLayout(this);
        tb.setOrientation(LinearLayout.HORIZONTAL);
        tb.setGravity(Gravity.CENTER_VERTICAL);
        testBtn = pill("Run 2 min", SMALL);
        testBtn2 = pill("Run 10 min", CARD2);
        tb.addView(testBtn);
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(-2, -2); gap.leftMargin = px(12);
        tb.addView(testBtn2, gap);
        testStatus = text("All 8 cores run a checked workload. A wrong result lowers that group by one step; "
                + "the test stops at " + STOP_TEMP + " °C.", 15, SUB, false);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(0, -2, 1f); sp.leftMargin = px(20);
        tb.addView(testStatus, sp);
        tCard.addView(tb);
        root.addView(tCard, top(new LinearLayout.LayoutParams(-1, -2)));
        testBtn.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (testing) testing = false; else startTest(2 * 60);
        } });
        testBtn2.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (testing) testing = false; else startTest(10 * 60);
        } });

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.addView(root);
        setContentView(sv);
        buildProfiles();
        tick.run();
    }

    int px(float v) { return (int) (v * dp + 0.5f); }

    TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(sp); t.setTextColor(color);
        t.setTypeface(Typeface.create("sans-serif" + (bold ? "-medium" : ""), Typeface.NORMAL));
        return t;
    }

    TextView label(String s) {
        TextView t = text(s, 13, SUB, true);
        t.setLetterSpacing(0.12f);
        t.setPadding(0, 0, 0, px(6));
        return t;
    }

    TextView hint(String s) {
        TextView t = text(s, 13, 0xFF5F6673, false);
        t.setPadding(0, px(10), 0, 0);
        return t;
    }

    GradientDrawable round(int color, float r) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color); g.setCornerRadius(px(r));
        return g;
    }

    LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(px(22), px(18), px(22), px(20));
        c.setBackground(round(CARD, 20));
        return c;
    }

    LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, -2); rl.topMargin = px(16); r.setLayoutParams(rl);
        return r;
    }

    LinearLayout.LayoutParams top(LinearLayout.LayoutParams l) { l.topMargin = px(16); l.rightMargin = px(16); return l; }

    LinearLayout.LayoutParams weight(float w) {
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, w);
        l.rightMargin = px(16);
        return l;
    }

    TextView pill(String s, int color) {
        TextView t = text(s, 15, color == CARD2 ? TEXT : BG, true);
        t.setPadding(px(24), px(12), px(24), px(12));
        t.setBackground(round(color, 24));
        return t;
    }

    // ------------------------------------------------------------------ profiles
    String pName(int i) { return prefs.getString("p" + i + "_name", DEF_NAME[i]); }
    int pSmall(int i) { return prefs.getInt("p" + i + "_s", DEF_S[i]); }
    int pBig(int i) { return prefs.getInt("p" + i + "_b", DEF_B[i]); }

    void buildProfiles() {
        profileRow.removeAllViews();
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            boolean active = pSmall(i) == max0 && pBig(i) == max6;
            LinearLayout c = card();
            GradientDrawable bg = round(active ? 0xFF1B2733 : CARD, 20);
            if (active) bg.setStroke(px(2), SMALL);
            c.setBackground(bg);

            LinearLayout top = new LinearLayout(this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            TextView n = text(pName(i), 22, TEXT, true);
            top.addView(n, new LinearLayout.LayoutParams(0, -2, 1f));
            if (active) {
                TextView chip = text("ACTIVE", 12, BG, true);
                chip.setPadding(px(10), px(3), px(10), px(3));
                chip.setBackground(round(SMALL, 10));
                top.addView(chip);
            }
            TextView edit = text("  ✎", 22, SUB, false);
            edit.setPadding(px(14), 0, 0, 0);
            top.addView(edit);
            c.addView(top);

            LinearLayout v = new LinearLayout(this);
            v.setOrientation(LinearLayout.HORIZONTAL);
            v.setPadding(0, px(10), 0, 0);
            v.addView(stat("SMALL", pSmall(i), SMALL, STOCK_SMALL), new LinearLayout.LayoutParams(0, -2, 1f));
            v.addView(stat("BIG", pBig(i), BIG, STOCK_BIG), new LinearLayout.LayoutParams(0, -2, 1f));
            c.addView(v);
            String note = pSmall(i) <= STOCK_SMALL && pBig(i) <= STOCK_BIG ? "Factory speeds"
                    : pSmall(i) > 2002000 ? "Small > 2002 MHz failed a test on this board" : "Overclock · run the test after applying";
            TextView nt = text(note, 13, pSmall(i) > 2002000 ? WARN : 0xFF5F6673, false);
            nt.setPadding(0, px(10), 0, 0);
            c.addView(nt);

            c.setOnClickListener(new View.OnClickListener() { public void onClick(View x) { send(pSmall(idx), pBig(idx)); buildProfiles(); } });
            c.setOnLongClickListener(new View.OnLongClickListener() { public boolean onLongClick(View x) { editProfile(idx); return true; } });
            edit.setOnClickListener(new View.OnClickListener() { public void onClick(View x) { editProfile(idx); } });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            lp.rightMargin = px(16);
            profileRow.addView(c, lp);
        }
    }

    LinearLayout stat(String what, int khz, int color, int stock) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.addView(text(what, 12, SUB, true));
        TextView t = text(khz / 1000 + " MHz", 20, color, true);
        l.addView(t);
        int d = (khz - stock) / 1000;
        l.addView(text(d > 0 ? "+" + d + " MHz" : d == 0 ? "stock" : d + " MHz", 12, d > 0 ? color : SUB, false));
        return l;
    }

    String[] stepNames(int[] st, int stock) {
        String[] s = new String[st.length];
        for (int i = 0; i < st.length; i++) {
            int v = st[st.length - 1 - i];
            s[i] = v / 1000 + " MHz" + (v > stock ? "   overclock" : v == stock ? "   stock" : "");
        }
        return s;
    }

    int indexOf(int[] st, int v) {
        for (int i = 0; i < st.length; i++) if (st[st.length - 1 - i] == v) return i;
        return 0;
    }

    void editProfile(final int i) {
        if (steps0.length == 0 || steps6.length == 0) return;
        LinearLayout f = new LinearLayout(this);
        f.setOrientation(LinearLayout.VERTICAL);
        f.setPadding(px(24), px(12), px(24), 0);
        final EditText name = new EditText(this);
        name.setText(pName(i)); name.setSingleLine(true);
        f.addView(text("Name", 13, SUB, true)); f.addView(name);
        final Spinner s = new Spinner(this), b = new Spinner(this);
        s.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, stepNames(steps0, STOCK_SMALL)));
        b.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, stepNames(steps6, STOCK_BIG)));
        s.setSelection(indexOf(steps0, pSmall(i)));
        b.setSelection(indexOf(steps6, pBig(i)));
        TextView l1 = text("Small cores (0–5)", 13, SUB, true); l1.setPadding(0, px(14), 0, 0);
        TextView l2 = text("Big cores (6–7)", 13, SUB, true); l2.setPadding(0, px(14), 0, 0);
        f.addView(l1); f.addView(s); f.addView(l2); f.addView(b);
        new AlertDialog.Builder(this).setTitle("Edit profile " + (i + 1)).setView(f)
                .setPositiveButton("Save", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    String n = name.getText().toString().trim();
                    prefs.edit().putString("p" + i + "_name", n.isEmpty() ? DEF_NAME[i] : n)
                            .putInt("p" + i + "_s", steps0[steps0.length - 1 - s.getSelectedItemPosition()])
                            .putInt("p" + i + "_b", steps6[steps6.length - 1 - b.getSelectedItemPosition()]).apply();
                    buildProfiles();
                } })
                .setNeutralButton("Default", new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    prefs.edit().remove("p" + i + "_name").remove("p" + i + "_s").remove("p" + i + "_b").apply();
                    buildProfiles();
                } })
                .setNegativeButton("Cancel", null).show();
    }

    // ------------------------------------------------------------------ data
    @Override
    protected void onDestroy() { testing = false; h.removeCallbacksAndMessages(null); super.onDestroy(); }

    private final Runnable tick = new Runnable() {
        public void run() {
            Log.i(TAG, "cpustat");
            h.postDelayed(new Runnable() { public void run() { load(); } }, 700);
            h.postDelayed(this, 2000);
        }
    };

    static int[] nums(String s) {
        List<Integer> l = new ArrayList<>();
        for (String t : s.trim().split("\\s+")) try { l.add(Integer.parseInt(t)); } catch (NumberFormatException e) { }
        int[] a = new int[l.size()];
        for (int i = 0; i < a.length; i++) a[i] = l.get(i);
        Arrays.sort(a);
        return a;
    }

    void load() {
        String s = Settings.Global.getString(getContentResolver(), "a7z_cpu");
        if (s == null || !s.contains(";")) { smallSub.setText("Waiting for the A7Z service…"); return; }
        String[] part = s.split(";", -1);
        String[] f = part[0].trim().split("\\s+");
        int o0 = max0, o6 = max6;
        try {
            cur0 = Integer.parseInt(f[0]); cur6 = Integer.parseInt(f[1]);
            max0 = Integer.parseInt(f[2]); max6 = Integer.parseInt(f[3]);
            temp = f.length > 4 ? Double.parseDouble(f[4]) : 0;
        } catch (RuntimeException e) { return; }
        if (part.length > 2) { steps0 = nums(part[1]); steps6 = nums(part[2]); }
        if (part.length > 3) {
            for (String c : part[3].trim().split("\\s+")) {
                try {
                    int k = c.indexOf(':'), m = c.indexOf(',');
                    int n = Integer.parseInt(c.substring(0, k));
                    long busy = Long.parseLong(c.substring(k + 1, m)), tot = Long.parseLong(c.substring(m + 1));
                    if (n < 0 || n > 7) continue;
                    long db = busy - prevBusy[n], dt = tot - prevTotal[n];
                    if (prevTotal[n] > 0 && dt > 0) cores.load[n] = Math.max(0, Math.min(1f, db / (float) dt));
                    prevBusy[n] = busy; prevTotal[n] = tot;
                } catch (RuntimeException e) { }
            }
        }
        smallMhz.setText(cur0 / 1000 + " MHz");
        bigMhz.setText(cur6 / 1000 + " MHz");
        smallSub.setText(sub(max0, STOCK_SMALL));
        bigSub.setText(sub(max6, STOCK_BIG));
        gauge.add((float) temp);
        cores.cur0 = cur0; cores.cur6 = cur6;
        cores.invalidate();
        if (o0 != max0 || o6 != max6) buildProfiles();
        if (crashed && steps0.length > 0 && steps6.length > 0) {
            crashed = false;
            prefs.edit().putBoolean("test_on", false).apply();
            int s0 = lower(steps0, max0, STOCK_SMALL), s6 = lower(steps6, max6, STOCK_BIG);
            send(s0, s6);
            testNote = "The last test ended with a crash, so both groups were lowered one step (now "
                    + s0 / 1000 + " / " + s6 / 1000 + " MHz).";
            testStatus.setText(testNote); testStatus.setTextColor(WARN);
            buildProfiles();
        }
        if (testing) showTest();
    }

    static String sub(int max, int stock) {
        int d = (max - stock) / 1000;
        return "limit " + max / 1000 + " MHz  ·  " + (d > 0 ? "+" + d + " over stock" : d == 0 ? "stock" : "below stock");
    }

    void pick(final boolean small) {
        final int[] st = small ? steps0 : steps6;
        if (st.length == 0) return;
        final int stock = small ? STOCK_SMALL : STOCK_BIG;
        new AlertDialog.Builder(this).setTitle(small ? "Small cores (0–5)" : "Big cores (6–7)")
                .setSingleChoiceItems(stepNames(st, stock), indexOf(st, small ? max0 : max6), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        int v = st[st.length - 1 - w];
                        if (small) send(v, max6 > 0 ? max6 : STOCK_BIG); else send(max0 > 0 ? max0 : STOCK_SMALL, v);
                        buildProfiles();
                        d.dismiss();
                    }
                }).show();
    }

    void send(int small, int big) { Log.i(TAG, "cpu " + small + " " + big); max0 = small; max6 = big; }

    /** One step lower than the current limit of the group (never below stock). */
    int lower(int[] st, int cur, int stock) {
        int best = stock;
        for (int v : st) if (v < cur && v >= stock) best = Math.max(best, v);
        return best;
    }

    // ------------------------------------------------------------------ stability test
    static byte[] work(byte[] buf, int rounds) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = new byte[32];
        double acc = 1.0;
        for (int r = 0; r < rounds; r++) {
            md.update(buf); md.update(d); d = md.digest();
            for (int i = 0; i < 2000; i++) acc = acc * 1.0000001 + Math.sqrt(i + (d[i & 31] & 0xff));
        }
        long bits = Double.doubleToLongBits(acc);
        for (int i = 0; i < 8; i++) d[i] ^= (byte) (bits >>> (i * 8));
        return d;
    }

    static void pin(int cpu) {
        try {
            Runtime.getRuntime().exec(new String[] {"/system/bin/taskset", "-p", Integer.toHexString(1 << cpu),
                    String.valueOf(android.os.Process.myTid())}).waitFor();
        } catch (Exception e) { }
    }

    void startTest(int seconds) {
        final byte[] buf = new byte[256 * 1024];
        for (int i = 0; i < buf.length; i++) buf[i] = (byte) (i * 131 + 7);
        final byte[] ref;
        try { ref = work(buf, 40); } catch (Exception e) { testStatus.setText("Test cannot start: " + e); return; }
        Arrays.fill(runs, 0); Arrays.fill(errors, 0);
        testing = true; testEnd = System.currentTimeMillis() + seconds * 1000L;
        prefs.edit().putBoolean("test_on", true).commit();
        cores.testing = true; cores.runs = runs; cores.errors = errors;
        testBtn.setText("Stop"); testBtn.setBackground(round(BAD, 24));
        testBtn2.setVisibility(View.GONE);
        testStatus.setTextColor(TEXT);
        for (int c = 0; c < 8; c++) {
            final int cpu = c;
            new Thread(new Runnable() { public void run() {
                pin(cpu);
                while (testing && System.currentTimeMillis() < testEnd) {
                    try {
                        byte[] d = work(buf, 40);
                        runs[cpu]++;
                        if (!Arrays.equals(d, ref)) { errors[cpu]++; onError(cpu); }
                    } catch (Exception e) { errors[cpu]++; }
                }
            } }, "a7z-test-" + c).start();
        }
        h.post(new Runnable() { public void run() {
            if (testing && System.currentTimeMillis() < testEnd && temp < STOP_TEMP) { showTest(); h.postDelayed(this, 1000); return; }
            String why = temp >= STOP_TEMP ? "Stopped at " + STOP_TEMP + " °C" : testing ? "Finished" : "Stopped";
            testing = false;
            prefs.edit().putBoolean("test_on", false).commit();
            testBtn.setText("Run 2 min"); testBtn.setBackground(round(SMALL, 24));
            testBtn2.setVisibility(View.VISIBLE);
            long e = 0, r = 0; for (int i = 0; i < 8; i++) { e += errors[i]; r += runs[i]; }
            testStatus.setText(why + "  ·  " + r + " checked runs  ·  " + (e == 0 ? "no wrong results ✓"
                    : e + " wrong results, limits lowered to " + max0 / 1000 + " / " + max6 / 1000 + " MHz"));
            testStatus.setTextColor(e == 0 ? GOOD : BAD);
            cores.invalidate();
        } });
    }

    void onError(final int cpu) {
        h.post(new Runnable() { public void run() {
            if (cpu < 6) { int v = lower(steps0, max0, STOCK_SMALL); if (v != max0) send(v, max6); }
            else { int v = lower(steps6, max6, STOCK_BIG); if (v != max6) send(max0, v); }
            buildProfiles();
        } });
    }

    void showTest() {
        long left = Math.max(0, (testEnd - System.currentTimeMillis()) / 1000);
        long e = 0; for (long x : errors) e += x;
        testStatus.setText(String.format("Testing  ·  %d:%02d left  ·  limits %d / %d MHz  ·  %s",
                left / 60, left % 60, max0 / 1000, max6 / 1000, e == 0 ? "no errors so far" : e + " wrong results"));
        testStatus.setTextColor(e == 0 ? TEXT : BAD);
        cores.invalidate();
    }

    static int heat(float t) {
        if (t < 60) return GOOD;
        if (t < 80) return WARN;
        return BAD;
    }

    // ------------------------------------------------------------------ views
    /** Temperature arc with the last three minutes as a line below it. */
    static class Gauge extends View {
        final float[] hist = new float[90];
        int n;
        final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG), txt = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF r = new RectF();
        final Path path = new Path();
        Gauge(Context c) {
            super(c);
            arc.setStyle(Paint.Style.STROKE); arc.setStrokeCap(Paint.Cap.ROUND);
            line.setStyle(Paint.Style.STROKE); line.setStrokeJoin(Paint.Join.ROUND);
            txt.setTextAlign(Paint.Align.CENTER);
            txt.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        }
        void add(float t) {
            if (n < hist.length) hist[n++] = t;
            else { System.arraycopy(hist, 1, hist, 0, hist.length - 1); hist[hist.length - 1] = t; }
            invalidate();
        }
        @Override protected void onDraw(Canvas c) {
            float d = getResources().getDisplayMetrics().density;
            float w = getWidth(), ht = getHeight();
            float t = n > 0 ? hist[n - 1] : 0;
            float size = Math.min(w * 0.55f, ht * 0.95f), sw = 14 * d;
            float cx = w * 0.30f, cy = ht * 0.52f;
            r.set(cx - size / 2 + sw, cy - size / 2 + sw, cx + size / 2 - sw, cy + size / 2 - sw);
            arc.setStrokeWidth(sw); arc.setShader(null); arc.setColor(CARD2);
            c.drawArc(r, 135, 270, false, arc);
            float frac = Math.max(0, Math.min(1, (t - 30) / 70f));
            arc.setColor(heat(t));
            if (frac > 0) c.drawArc(r, 135, 270 * frac, false, arc);
            txt.setColor(TEXT); txt.setTextSize(44 * d);
            c.drawText(n > 0 ? String.format("%.1f°", t) : "—", cx, cy + 14 * d, txt);
            txt.setColor(SUB); txt.setTextSize(13 * d);
            c.drawText(t < 60 ? "cool" : t < 80 ? "warm" : t < 90 ? "hot" : "throttling", cx, cy + 40 * d, txt);
            c.drawText("30", r.left + 4 * d, r.bottom + 6 * d, txt);
            c.drawText("100 °C", r.right - 4 * d, r.bottom + 6 * d, txt);

            // history
            float gx = w * 0.60f, gw = w - gx - 4 * d, gy = ht * 0.18f, gh = ht * 0.62f;
            txt.setTextAlign(Paint.Align.LEFT);
            c.drawText("last 3 min", gx, gy - 8 * d, txt);
            float lo = 30, hi = 100;
            line.setStrokeWidth(1 * d); line.setShader(null); line.setColor(CARD2);
            for (int g = 40; g <= 90; g += 25) { float y = gy + gh * (1 - (g - lo) / (hi - lo)); c.drawLine(gx, y, gx + gw, y, line); }
            if (n > 1) {
                path.reset();
                for (int i = 0; i < n; i++) {
                    float x = gx + gw * i / (hist.length - 1f), y = gy + gh * (1 - (Math.max(lo, Math.min(hi, hist[i])) - lo) / (hi - lo));
                    if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
                }
                line.setStrokeWidth(3 * d);
                line.setShader(new LinearGradient(0, gy, 0, gy + gh, new int[] {BAD, WARN, GOOD}, new float[] {0.15f, 0.4f, 0.75f}, Shader.TileMode.CLAMP));
                c.drawPath(path, line);
            }
            float max = 0; for (int i = 0; i < n; i++) max = Math.max(max, hist[i]);
            c.drawText(n > 0 ? String.format("peak %.1f °C", max) : "", gx, gy + gh + 22 * d, txt);
            txt.setTextAlign(Paint.Align.CENTER);
        }
    }

    /** Eight vertical load bars; during a test each core shows its checked runs and errors. */
    static class Cores extends View {
        final float[] load = new float[8], shown = new float[8];
        int cur0, cur6;
        boolean testing;
        long[] runs, errors;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF r = new RectF();
        Cores(Context c) {
            super(c);
            txt.setTextAlign(Paint.Align.CENTER);
            txt.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        }
        @Override protected void onDraw(Canvas c) {
            float d = getResources().getDisplayMetrics().density;
            float w = getWidth(), ht = getHeight();
            float gap = 18 * d, groupGap = 40 * d;
            float bw = (w - groupGap - gap * 6) / 8f;
            float top = 34 * d, bot = ht - 44 * d;
            boolean moving = false;
            for (int i = 0; i < 8; i++) {
                shown[i] += (load[i] - shown[i]) * 0.5f;
                if (Math.abs(load[i] - shown[i]) > 0.01f) moving = true;
                float x = i * (bw + gap) + (i >= 6 ? groupGap - gap : 0);
                int col = i < 6 ? SMALL : BIG;
                r.set(x, top, x + bw, bot);
                p.setShader(null); p.setColor(CARD2);
                c.drawRoundRect(r, 10 * d, 10 * d, p);
                float fh = (bot - top) * shown[i];
                if (fh > 2) {
                    r.set(x, bot - fh, x + bw, bot);
                    p.setShader(new LinearGradient(0, bot - fh, 0, bot, col, (col & 0x00FFFFFF) | 0x55000000, Shader.TileMode.CLAMP));
                    c.drawRoundRect(r, 10 * d, 10 * d, p);
                }
                txt.setTextSize(18 * d); txt.setColor(TEXT);
                c.drawText(Math.round(load[i] * 100) + "%", x + bw / 2, top - 10 * d, txt);
                txt.setTextSize(13 * d); txt.setColor(SUB);
                c.drawText("CPU " + i, x + bw / 2, bot + 20 * d, txt);
                if (testing && runs != null) {
                    boolean bad = errors[i] > 0;
                    txt.setColor(bad ? BAD : GOOD);
                    c.drawText(bad ? errors[i] + " wrong" : runs[i] + " ✓", x + bw / 2, bot + 38 * d, txt);
                } else {
                    txt.setColor(col);
                    c.drawText((i < 6 ? cur0 : cur6) / 1000 + " MHz", x + bw / 2, bot + 38 * d, txt);
                }
            }
            if (moving) postInvalidateDelayed(40);
        }
    }
}
