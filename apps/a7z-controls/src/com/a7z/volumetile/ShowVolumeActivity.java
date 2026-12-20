package com.a7z.volumetile;

import android.app.Activity;
import android.content.Context;
import android.media.AudioManager;
import android.os.Bundle;

/** Invisible: asks Android to show its volume slider for media, then closes. */
public class ShowVolumeActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_SAME,
                AudioManager.FLAG_SHOW_UI);
        finish();
        overridePendingTransition(0, 0);
    }
}
