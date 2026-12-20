package android.service.quicksettings;

// Compile-time stub only (Ubuntu ships the API 23 android.jar; TileService is API 24+).
// Not packaged into the APK: the real class comes from the device.
public class TileService extends android.app.Service {
    public android.os.IBinder onBind(android.content.Intent i) { throw new RuntimeException("stub"); }
    public void onStartListening() {}
    public void onStopListening() {}
    public void onTileAdded() {}
    public void onClick() {}
    public final Tile getQsTile() { throw new RuntimeException("stub"); }
    public final void startActivityAndCollapse(android.app.PendingIntent p) { throw new RuntimeException("stub"); }
}
