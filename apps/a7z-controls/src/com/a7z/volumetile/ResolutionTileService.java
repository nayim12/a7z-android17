package com.a7z.volumetile;

import android.app.PendingIntent;
import android.content.Intent;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Quick settings tile "Resolution": shows Android's drawing size; tap opens the resolution screen. */
public class ResolutionTileService extends TileService {

    @Override
    public void onStartListening() {
        Tile t = getQsTile();
        if (t == null) return;
        String fb = Settings.Global.getString(getContentResolver(), "a7z_hdmi_fb");
        t.setLabel("Resolution");
        t.setSubtitle(fb == null || "null".equals(fb) ? "" : fb.replace("x", "×"));
        t.setState(Tile.STATE_INACTIVE);
        t.updateTile();
    }

    @Override
    public void onClick() {
        Intent i = new Intent(this, ResolutionActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 1, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        startActivityAndCollapse(pi);
    }
}
