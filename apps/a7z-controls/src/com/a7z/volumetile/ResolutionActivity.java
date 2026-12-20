package com.a7z.volumetile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.os.Handler;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HDMI drawing size. Android is drawn at a fixed size and the display engine scales it to the monitor.
 * The a7z_hdmi system service (heapprofd.rc, patch H2) sets the size and restarts the board; after the
 * restart this screen opens and asks "Keep?". Without an answer within 45 s the old size comes back.
 * Requests go through the log (tag A7ZHDMI); the service publishes settings global a7z_hdmi_out
 * (monitor mode line), a7z_hdmi_fb (current size, "WxH") and a7z_hdmi_trial ("new,old" during a trial).
 */
public class ResolutionActivity extends Activity {
    static final String TAG = "A7ZHDMI";
    static final String[] SIZES = {"3840x2160", "2560x1440", "1920x1080", "1600x900", "1280x720"};
    static final Pattern WH = Pattern.compile("(\\d+)\\s*x\\s*(\\d+)");

    private final Handler h = new Handler();
    private final List<String> labels = new ArrayList<>();
    private final List<String> sizes = new ArrayList<>();
    private ArrayAdapter<String> adapter;
    private ListView list;
    private TextView info, modesView;
    static final Pattern MODE = Pattern.compile("(\\d+)\\s*x\\s*(\\d+)\\s*@\\s*([0-9.]+)\\s*Hz");
    private AlertDialog dialog;
    private boolean asked;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setTitle("HDMI resolution");
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(p, p, p, p);
        info = new TextView(this);
        info.setTextSize(16);
        info.setPadding(0, 0, 0, p);
        root.addView(info);
        list = new ListView(this);
        list.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_single_choice, labels);
        list.setAdapter(adapter);
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View v, int pos, long id) {
                choose(sizes.get(pos));
            }
        });
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1f));
        modesView = new TextView(this);
        modesView.setTextSize(14);
        modesView.setPadding(0, p, 0, 0);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(modesView);
        root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 0.8f));
        setContentView(root);
        Log.i(TAG, "list");
        h.postDelayed(new Runnable() { public void run() { load(); } }, 800);
    }

    String setting(String key) {
        String v = Settings.Global.getString(getContentResolver(), key);
        return v == null || "null".equals(v) ? "" : v.trim();
    }

    static int[] wh(String s) {
        Matcher m = WH.matcher(s);
        return m.find() ? new int[] {Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))} : null;
    }

    /** "  * [203] 3840x2160@60.00Hz ..." -> " @ 60.00 Hz" (the HDMI output rate the screen chose). */
    static String hz(String s) {
        Matcher m = Pattern.compile("@\\s*([0-9.]+)\\s*Hz").matcher(s);
        return m.find() ? " @ " + m.group(1) + " Hz" : "";
    }

    /** "60.00" -> "60", "59.940" -> "59.94". */
    static String rate(String r) {
        String s = r.contains(".") ? r.replaceAll("0+$", "").replaceAll("\\.$", "") : r;
        return s;
    }

    /** Monitor modes grouped by size: "2560x1080" -> ["60", "59.94", "50"], in the monitor's order. */
    static java.util.LinkedHashMap<String, List<String>> rates(String modes) {
        java.util.LinkedHashMap<String, List<String>> g = new java.util.LinkedHashMap<>();
        for (String line : modes.split(";")) {
            Matcher m = MODE.matcher(line);
            if (!m.find()) continue;
            String k = m.group(1) + "x" + m.group(2), r = rate(m.group(3));
            List<String> l = g.get(k);
            if (l == null) { l = new ArrayList<>(); g.put(k, l); }
            if (!l.contains(r)) l.add(r);
        }
        return g;
    }

    static String join(List<String> l) {
        StringBuilder b = new StringBuilder();
        for (String s : l) { if (b.length() > 0) b.append(" / "); b.append(s); }
        return b.append(" Hz").toString();
    }

    void load() {
        String out = setting("a7z_hdmi_out"), fb = setting("a7z_hdmi_fb"), trial = setting("a7z_hdmi_trial");
        int[] mon = wh(out);
        java.util.LinkedHashMap<String, List<String>> g = rates(setting("a7z_hdmi_modes"));
        String outKey = mon != null ? mon[0] + "x" + mon[1] : "";
        String outRate = "";
        Matcher om = MODE.matcher(out);
        if (om.find()) outRate = rate(om.group(3));
        labels.clear(); sizes.clear();
        int current = -1;
        for (String s : SIZES) {
            int[] d = wh(s);
            boolean bigger = mon != null && (d[0] > mon[0] || d[1] > mon[1]);
            if (bigger && !s.equals("3840x2160")) continue;
            if (s.equals(fb)) current = sizes.size();
            sizes.add(s);
            String l = s.replace("x", " × ");
            if (s.equals("3840x2160")) l = "4K  " + l + (bigger ? "   (needs a 4K TV connected)" : "");
            if (mon != null && d[0] == mon[0] && d[1] == mon[1]) l += "   (monitor's own size, sharpest)";
            if (s.equals("1920x1080")) l += "   (standard)";
            List<String> r = g.get(s);
            if (s.equals(outKey) && !outRate.isEmpty()) l += "\n      HDMI now @ " + outRate + " Hz";
            else if (r != null) l += "\n      monitor accepts " + join(r) + " at this size";
            labels.add(l);
        }
        StringBuilder mb = new StringBuilder("All modes this monitor accepts (the HDMI output uses its preferred one, chosen at boot):\n");
        for (java.util.Map.Entry<String, List<String>> e : g.entrySet()) {
            mb.append("•  ").append(e.getKey().replace("x", " × ")).append("   ").append(join(e.getValue()));
            if (e.getKey().equals(outKey)) mb.append("   ← in use @ ").append(outRate).append(" Hz");
            mb.append('\n');
        }
        modesView.setText(g.isEmpty() ? "" : mb.toString());
        adapter.notifyDataSetChanged();
        if (current >= 0) { list.setItemChecked(current, true); list.setSelection(current); }
        if (fb.isEmpty()) {
            info.setText("Waiting for the resolution service (starts about 10 s after boot). "
                    + "If this stays, the system patch H2 is not on this card.");
        } else {
            info.setText("Android draws at " + fb.replace("x", " × ") + "; the monitor runs at "
                    + (mon != null ? mon[0] + " × " + mon[1] + hz(out) : "?") + " and the picture is scaled to fit.\n"
                    + "Choosing a size restarts the board. Afterwards you have 45 s to keep it, "
                    + "otherwise the old size comes back by itself.\n"
                    + "Auto: when the board starts with a different screen, it switches to that screen's own size by itself "
                    + "(one extra restart). Your own choice stays while the same screen is connected.");
        }
        if (!trial.isEmpty() && !asked) askKeep(trial);
    }

    void choose(final String size) {
        if (size.equals(setting("a7z_hdmi_fb"))) return;
        int[] mon = wh(setting("a7z_hdmi_out")), d = wh(size);
        if (mon == null || d[0] > mon[0] || d[1] > mon[1]) {
            // Scaling a bigger picture down to the screen garbles the image on this display engine.
            new AlertDialog.Builder(this)
                    .setTitle("Connect a 4K screen first")
                    .setMessage("This screen runs at " + (mon != null ? mon[0] + " × " + mon[1] : "an unknown size")
                            + ". Drawing Android larger than the screen garbles the picture. "
                            + "Start the board with the 4K TV connected, then choose 4K here.")
                    .setPositiveButton("OK", null)
                    .show();
            load();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Draw Android at " + size.replace("x", " × ") + "?")
                .setMessage("The board restarts now. After the restart, tap Keep within 45 s. "
                        + "If the screen stays black, wait: it switches back and restarts again by itself.")
                .setPositiveButton("Restart", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        Log.i(TAG, "fb " + size);
                        info.setText("Restarting…");
                    }
                })
                .setNegativeButton("Cancel", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) { load(); }
                })
                .show();
    }

    void askKeep(String trial) {
        asked = true;
        String[] t = trial.split(",");
        final String now = t[0], old = t.length > 1 ? t[1] : "";
        dialog = new AlertDialog.Builder(this)
                .setTitle("Keep " + now.replace("x", " × ") + "?")
                .setMessage("Going back to " + old.replace("x", " × ") + " soon")
                .setCancelable(false)
                .setPositiveButton("Keep", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        Log.i(TAG, "keep");
                        h.postDelayed(new Runnable() { public void run() { load(); } }, 2000);
                    }
                })
                .setNegativeButton("Go back", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        Log.i(TAG, "revert");
                        info.setText("Restarting…");
                    }
                })
                .create();
        dialog.show();
        new CountDownTimer(35000, 1000) {
            public void onTick(long left) {
                if (dialog.isShowing()) dialog.setMessage("Going back to " + old.replace("x", " × ")
                        + " in about " + (left / 1000 + 1) + " s");
            }
            public void onFinish() {
                if (dialog.isShowing()) dialog.setMessage("Going back to " + old.replace("x", " × ") + "…");
            }
        }.start();
    }
}
