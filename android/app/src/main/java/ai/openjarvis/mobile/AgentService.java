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
    private volatile String transcript = "", status = "Starting Python…";
    private volatile String conversations = "{\"chats\":[]}";
    private final StringBuilder live = new StringBuilder();
    private volatile boolean ready;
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
    private boolean renderQueued;
    private final Runnable render = () -> {
        synchronized (this) { renderQueued = false; }
        String text;
        synchronized (live) { text = transcript + live.toString(); }
        Listener l = listener;
        if (l != null) l.update(text, status, busy || !ready);
    };
    private synchronized void publish(String nextStatus) {
        status = nextStatus;
        // At most one pending frame: long streams do not flood the main looper.
        if (!renderQueued) { renderQueued = true; main.postDelayed(render, busy ? 40 : 0); }
    }
    public String conversationsJson() { return conversations; }
    public String exportText() { return transcript; }
    public void newChat() { changeChat("new_chat", 0); }
    public void selectChat(int id) { changeChat("select_chat", id); }
    public void deleteChat() { changeChat("delete_chat", 0); }
    private void changeChat(String method, int id) {
        if (busy || !ready) return;
        busy = true; publish("Updating conversations…");
        worker.execute(() -> {
            String result = "Ready";
            try {
                if (method.equals("select_chat")) backend.callAttr(method, id);
                else backend.callAttr(method);
                reload();
            } catch (Exception e) { result = "Could not update conversation"; }
            final String outcome = result;
            main.post(() -> { busy = false; publish(outcome); });
        });
    }
    private void reload() throws JSONException {
        JSONArray rows = new JSONArray(backend.callAttr("history_json").toString());
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            text.append(row.getString("role").equals("user") ? "YOU\n" : "JARVIS\n").append(row.getString("content")).append("\n\n");
        }
        transcript = text.toString();
        conversations = backend.callAttr("conversations_json").toString();
    }
    public boolean send(String text) {
        if (busy || !ready) return false;
        final String config;
        try {
            JSONObject saved = new SecureConfig(this).load();
            String provider = saved.optString("provider", "openai");
            String keyName = provider.equals("anthropic") ? "ANTHROPIC_API_KEY" : provider.equals("gemini") ? "GEMINI_API_KEY" : "OPENAI_API_KEY";
            if (saved.optString("model", "").trim().isEmpty()) { publish("Choose a model in Settings first"); return false; }
            if (!provider.equals("custom") && saved.optString(keyName, "").trim().isEmpty()) {
                publish("Add your " + provider + " API key in Settings first"); return false;
            }
            android.net.ConnectivityManager network = getSystemService(android.net.ConnectivityManager.class);
            android.net.NetworkCapabilities caps = network.getNetworkCapabilities(network.getActiveNetwork());
            if (caps == null || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                publish("You are offline. Your draft is kept; reconnect and send again."); return false;
            }
            config = saved.toString();
        }
        catch (Exception e) { publish("Cannot unlock settings. Re-save Settings."); return false; }
        busy = true; cancelled = false;
        try { startForegroundService(new Intent(this, AgentService.class)); }
        catch (RuntimeException e) { busy = false; publish("Android blocked background work. Keep the app visible and retry."); return false; }
        synchronized (live) { live.append("YOU\n").append(text).append("\n\nJARVIS\n"); }
        publish("Connecting…");
        worker.execute(() -> {
            String outcome = "Ready";
            try { outcome = backend.callAttr("chat_safe", text, config, new TokenSink()).toString(); }
            catch (Exception e) { outcome = "Request failed. Check API key, endpoint, model, network and quota."; }
            try { reload(); } catch (Exception e) { outcome = "Could not reload history"; }
            final String completedStatus = outcome;
            main.post(() -> {
                synchronized (live) { live.setLength(0); }
                stopForeground(STOP_FOREGROUND_REMOVE); stopSelf();
                busy = false; publish(completedStatus);
            });
        });
        return true;
    }
    public void cancel() { if (!busy) return; cancelled = true; publish("Stopping (network timeout up to 60 seconds)…"); }
    public void clear() {
        if (busy || !ready) return;
        busy = true; publish("Clearing data…");
        worker.execute(() -> {
            String outcome = "Chat and memory cleared";
            try {
                backend.callAttr("clear");
                SecureConfig vault = new SecureConfig(this);
                JSONObject config = vault.load(); config.put("memory", ""); vault.save(config);
                reload();
            } catch (Exception e) { outcome = "Could not clear all local data"; }
            final String result = outcome;
            main.post(() -> { busy = false; publish(result); });
        });
    }
    // Android 15 dataSync services have a time budget. Do not restart on timeout.
    @Override public void onTimeout(int startId, int fgsType) {
        cancelled = true; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf();
    }
    @Override public void onDestroy() { cancelled = true; listener = null; main.removeCallbacks(render); worker.shutdown(); super.onDestroy(); }
}
