package ai.openjarvis.mobile;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.*;
import com.chaquo.python.*;
import com.chaquo.python.android.AndroidPlatform;
import org.json.*;
import java.util.concurrent.*;

/** Owns the Python runtime and serializes all backend calls off the UI thread. */
public class AgentService extends Service {
    public interface Listener { void update(String transcript, String status, boolean busy); }
    public final class LocalBinder extends Binder { public AgentService get() { return AgentService.this; } }
    public final class TokenSink {
        public boolean isCancelled() { return cancelled; }
        public void onToken(String token) { synchronized (live) { live.append(token); } publish("Responding…"); }
    }
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean cancelled, busy;
    private volatile Listener listener;
    private PyObject backend;
    private String transcript = "", status = "Starting Python…";
    private final StringBuilder live = new StringBuilder();
    private boolean ready;
    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("agent", "Agent activity", NotificationManager.IMPORTANCE_LOW));
        worker.execute(() -> {
            try {
                if (!Python.isStarted()) Python.start(new AndroidPlatform(this));
                backend = Python.getInstance().getModule("mobile_backend").callAttr("create", getFilesDir().getAbsolutePath());
                reload(); ready = true; publish("Ready");
            } catch (Exception e) { publish("Backend initialization failed. Restart the app."); }
        });
    }
    private Notification notification() {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, AgentService.class).setAction("cancel"), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "agent").setContentTitle("OpenJarvis is responding")
            .setContentText("Tap Stop to cancel the request").setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(open).setOngoing(true).addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build();
    }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "cancel".equals(intent.getAction())) { cancel(); return START_NOT_STICKY; }
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(1, notification());
        // A started service is only used during a request. A bound activity keeps idle runtime alive.
        if (!busy) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); }
        return START_NOT_STICKY;
    }
    @Override public IBinder onBind(Intent intent) { return new LocalBinder(); }
    public void attach(Listener next) { listener = next; publish(status); }
    public void detach() { listener = null; }
    private void publish(String nextStatus) {
        status = nextStatus;
        final String text;
        synchronized (live) { text = transcript + live.toString(); }
        final boolean working = busy || !ready;
        main.post(() -> { Listener l = listener; if (l != null) l.update(text, nextStatus, working); });
    }
    private void reload() throws JSONException {
        JSONArray rows = new JSONArray(backend.callAttr("history_json").toString());
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            text.append(row.getString("role").equals("user") ? "YOU\n" : "JARVIS\n").append(row.getString("content")).append("\n\n");
        }
        transcript = text.toString();
    }
    public void send(String text) {
        if (busy || !ready) return;
        final String config;
        try { config = new SecureConfig(this).load().toString(); }
        catch (Exception e) { publish("Cannot unlock settings. Re-save Settings."); return; }
        busy = true; cancelled = false;
        try { startForegroundService(new Intent(this, AgentService.class)); }
        catch (RuntimeException e) { busy = false; publish("Android blocked background work. Keep the app visible and retry."); return; }
        synchronized (live) { live.append("YOU\n").append(text).append("\n\nJARVIS\n"); }
        publish("Connecting…");
        worker.execute(() -> {
            String outcome = "Ready";
            try { backend.callAttr("chat", text, config, new TokenSink()); if (cancelled) outcome = "Stopped"; }
            catch (Exception e) { outcome = "Request failed. Check API key, endpoint, model, network and quota."; }
            try { reload(); } catch (Exception e) { outcome = "Could not reload history"; }
            final String completedStatus = outcome;
            main.post(() -> {
                synchronized (live) { live.setLength(0); }
                stopForeground(STOP_FOREGROUND_REMOVE); stopSelf();
                busy = false; publish(completedStatus);
            });
        });
    }
    public void cancel() { cancelled = true; publish("Stopping (network timeout up to 60 seconds)…"); }
    public void clear() {
        if (busy || !ready) return;
        worker.execute(() -> {
            try {
                backend.callAttr("clear");
                SecureConfig vault = new SecureConfig(this);
                JSONObject config = vault.load(); config.put("memory", ""); vault.save(config);
                reload(); publish("Chat and memory cleared");
            } catch (Exception e) { publish("Could not clear all local data"); }
        });
    }
    // Android 15 dataSync services have a time budget. Do not restart on timeout.
    @Override public void onTimeout(int startId, int fgsType) {
        cancelled = true; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf();
    }
    @Override public void onDestroy() { cancelled = true; listener = null; worker.shutdown(); super.onDestroy(); }
}
