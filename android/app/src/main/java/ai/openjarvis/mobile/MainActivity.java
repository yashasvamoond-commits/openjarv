package ai.openjarvis.mobile;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.os.*;
import android.graphics.Color;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.util.*;

public class MainActivity extends Activity {
    private AgentService agent;
    private boolean bound;
    private TextView history, status;
    private EditText input;
    private Button send, settings, clear;
    private ScrollView scroll;
    private String rendered = null;
    private final ServiceConnection connection = new ServiceConnection() {
        public void onServiceConnected(ComponentName name, IBinder binder) {
            agent = ((AgentService.LocalBinder) binder).get();
            agent.attach((text, state, busy) -> {
                if (!text.equals(rendered)) { rendered = text; history.setText(text.isEmpty() ? "Your private workspace\n\nChoose a provider and model in Settings, then start a conversation. Chat and memory stay in app storage; messages are sent to your configured provider." : text); scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN)); }
                status.setText(state); send.setEnabled(!busy); settings.setEnabled(!busy); clear.setEnabled(!busy);
            });
        }
        public void onServiceDisconnected(ComponentName name) { agent = null; send.setEnabled(false); }
    };
    private int dp(int n) { return (int)(n * getResources().getDisplayMetrics().density); }
    private Button button(String label, LinearLayout parent) { Button b = new Button(this); b.setText(label); parent.addView(b); return b; }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout page = new LinearLayout(this); page.setOrientation(LinearLayout.VERTICAL); page.setPadding(dp(16), dp(28), dp(16), dp(12)); page.setBackgroundColor(Color.rgb(242,246,243));
        TextView title = new TextView(this); title.setText("OpenJarvis"); title.setTextSize(28); title.setTextColor(Color.rgb(18,70,60)); page.addView(title);
        status = new TextView(this); status.setText("Starting…"); page.addView(status);
        LinearLayout tools = new LinearLayout(this);
        settings = button("Settings", tools); clear = button("Clear data", tools); Button stop = button("Stop", tools); page.addView(tools);
        settings.setOnClickListener(v -> showSettings()); stop.setOnClickListener(v -> { if (agent != null) agent.cancel(); });
        clear.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("Delete chat and memory?").setMessage("API credentials are retained. This cannot be undone.").setNegativeButton("Cancel", null).setPositiveButton("Delete", (d,w) -> { if (agent != null) agent.clear(); }).show());
        scroll = new ScrollView(this); history = new TextView(this); history.setTextSize(17); history.setTextIsSelectable(true); history.setPadding(0,dp(20),0,dp(20)); scroll.addView(history); page.addView(scroll, new LinearLayout.LayoutParams(-1,0,1));
        input = new EditText(this); input.setHint("Message Jarvis"); input.setMinLines(1); input.setMaxLines(5); input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES); page.addView(input);
        LinearLayout actions = new LinearLayout(this); send = button("Send message", actions); send.setEnabled(false); page.addView(actions);
        send.setOnClickListener(v -> { String text = input.getText().toString().trim(); if (!text.isEmpty() && agent != null) { agent.send(text); input.setText(""); } });
        setContentView(page);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        bound = bindService(new Intent(this, AgentService.class), connection, BIND_AUTO_CREATE);
    }
    private void showSettings() {
        JSONObject config;
        try { config = new SecureConfig(this).load(); }
        catch (Exception e) { new AlertDialog.Builder(this).setMessage("Settings could not be decrypted. Saving new settings will replace the unreadable vault.").setPositiveButton("Continue", (d,w) -> editSettings(new JSONObject())).setNegativeButton("Cancel",null).show(); return; }
        editSettings(config);
    }
    private void editSettings(JSONObject config) {
        LinearLayout form = new LinearLayout(this); form.setOrientation(LinearLayout.VERTICAL); form.setPadding(dp(20),dp(8),dp(20),dp(8));
        TextView note = new TextView(this); note.setText("Keys are encrypted with Android Keystore. Custom endpoints receive your messages and selected API key. HTTPS only. Endpoint is an API base (e.g. https://host/v1). Custom uses OpenAI protocol/key. Local GGUF inference is not bundled."); form.addView(note);
        Spinner provider = new Spinner(this); String[] providers = {"openai","anthropic","gemini","custom"}; provider.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, providers)); provider.setSelection(Math.max(0, Arrays.asList(providers).indexOf(config.optString("provider","openai")))); form.addView(provider);
        LinkedHashMap<String, EditText> fields = new LinkedHashMap<>();
        String[][] specs = {{"model","Model ID (required)"},{"endpoint","Custom API base URL (optional)"},{"OPENAI_API_KEY","OpenAI API key"},{"ANTHROPIC_API_KEY","Anthropic API key"},{"GEMINI_API_KEY","Gemini API key"},{"memory","Persistent memory: one fact per line"}};
        for (String[] spec : specs) {
            TextView label = new TextView(this); label.setText(spec[1]); form.addView(label);
            EditText field = new EditText(this); field.setText(config.optString(spec[0], spec[0].equals("model") ? "gpt-4o-mini" : ""));
            field.setInputType(spec[0].endsWith("KEY") ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_CLASS_TEXT | (spec[0].equals("memory") ? InputType.TYPE_TEXT_FLAG_MULTI_LINE : InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD));
            field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO); form.addView(field); fields.put(spec[0],field);
        }
        ScrollView container = new ScrollView(this); container.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Workspace settings").setView(container).setNegativeButton("Cancel", null).setPositiveButton("Save",null).create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                JSONObject result = new JSONObject(); result.put("provider", provider.getSelectedItem().toString());
                for (Map.Entry<String,EditText> entry : fields.entrySet()) result.put(entry.getKey(),entry.getValue().getText().toString().trim());
                if (result.getString("model").isEmpty()) throw new IllegalArgumentException();
                String endpoint = result.getString("endpoint");
                if ((!endpoint.isEmpty() && !endpoint.startsWith("https://")) || (result.getString("provider").equals("custom") && endpoint.isEmpty())) throw new IllegalArgumentException();
                new SecureConfig(this).save(result); dialog.dismiss(); status.setText("Settings saved");
            } catch (Exception e) { Toast.makeText(this,"Could not save. Supply a model and valid HTTPS endpoint for custom providers.",Toast.LENGTH_LONG).show(); }
        })); dialog.show();
    }
    @Override protected void onDestroy() { if (agent != null) agent.detach(); if (bound) unbindService(connection); super.onDestroy(); }
}
