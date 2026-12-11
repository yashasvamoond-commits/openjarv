package ai.openjarvis.mobile;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.os.*;
import android.text.InputFilter;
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
    private Button send, settings, chats, more, stop;
    private ProgressBar progress;
    private ScrollView scroll;
    private String rendered;
    private String exportPending;
    private final ServiceConnection connection = new ServiceConnection() {
        public void onServiceConnected(ComponentName name, IBinder binder) {
            agent = ((AgentService.LocalBinder) binder).get();
            agent.attach((text, state, busy) -> {
                if (!text.equals(rendered)) {
                    boolean atBottom = scroll.getChildAt(0).getBottom() - scroll.getHeight() - scroll.getScrollY() < dp(96);
                    boolean initial = rendered == null;
                    rendered = text;
                    history.setText(text.isEmpty() ? "Your private workspace\n\nOpen Settings to choose a provider and model. Then ask a question below.\n\nUse Chats to keep topics separate. API keys stay on your device; messages and memory go to your selected provider." : text);
                    if (initial || atBottom) scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
                }
                status.setText(state); send.setEnabled(!busy); settings.setEnabled(!busy);
                chats.setEnabled(!busy); more.setEnabled(!busy); stop.setEnabled(busy);
                progress.setVisibility(busy ? View.VISIBLE : View.INVISIBLE);
            });
        }
        public void onServiceDisconnected(ComponentName name) { agent = null; send.setEnabled(false); }
    };
    private int dp(int n) { return (int)(n * getResources().getDisplayMetrics().density); }
    private Button button(String label, LinearLayout parent) {
        Button b = new Button(this); b.setText(label); b.setAllCaps(false); b.setMinWidth(0);
        parent.addView(b, new LinearLayout.LayoutParams(0, -2, 1)); return b;
    }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE);
        LinearLayout page = new LinearLayout(this); page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16), dp(20), dp(16), dp(12)); page.setBackgroundColor(getColor(R.color.background));
        page.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                v.setPadding(dp(16) + bars.left, dp(12) + bars.top, dp(16) + bars.right, dp(8) + bars.bottom);
            } else {
                v.setPadding(dp(16), dp(12) + insets.getSystemWindowInsetTop(), dp(16), dp(8) + insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        TextView title = new TextView(this); title.setText("OpenJarvis"); title.setTextSize(28); title.setTextColor(getColor(R.color.accent)); page.addView(title);
        status = new TextView(this); status.setText("Starting…"); status.setTextSize(14); page.addView(status);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); progress.setIndeterminate(true);
        page.addView(progress, new LinearLayout.LayoutParams(-1, dp(3)));
        LinearLayout tools = new LinearLayout(this);
        chats = button("Chats", tools); settings = button("Settings", tools); more = button("More", tools); page.addView(tools);
        settings.setOnClickListener(v -> showSettings()); chats.setOnClickListener(v -> showChats()); more.setOnClickListener(v -> showMore());
        scroll = new ScrollView(this); scroll.setFillViewport(true);
        history = new TextView(this); history.setTextSize(17); history.setLineSpacing(dp(3), 1); history.setTextIsSelectable(true);
        history.setPadding(0,dp(20),0,dp(20)); scroll.addView(history); page.addView(scroll, new LinearLayout.LayoutParams(-1,0,1));
        input = new EditText(this); input.setHint("Message Jarvis"); input.setMinLines(1); input.setMaxLines(5);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(16000)});
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO); input.setId(1001); page.addView(input);
        try { input.setText(new SecureConfig(this).load().optString("draft", "")); } catch (Exception ignored) { }
        LinearLayout actions = new LinearLayout(this); stop = button("Stop", actions); stop.setEnabled(false);
        send = button("Send", actions); send.setEnabled(false); page.addView(actions);
        stop.setOnClickListener(v -> { if (agent != null) agent.cancel(); });
        send.setOnClickListener(v -> {
            String text = input.getText().toString().trim();
            if (!text.isEmpty() && agent != null && agent.send(text)) { input.setText(""); saveDraft(); }
        });
        chats.setEnabled(false); more.setEnabled(false); settings.setEnabled(false);
        setContentView(page); page.requestApplyInsets();
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        bound = bindService(new Intent(this, AgentService.class), connection, BIND_AUTO_CREATE);
        if (state != null) exportPending = state.getString("export");
    }
    private void saveDraft() {
        try { SecureConfig vault = new SecureConfig(this); JSONObject config = vault.load(); config.put("draft", input.getText().toString()); vault.save(config); }
        catch (Exception e) { Toast.makeText(this,"Draft could not be saved",Toast.LENGTH_SHORT).show(); }
    }
    @Override protected void onPause() { saveDraft(); super.onPause(); }
    @Override protected void onSaveInstanceState(Bundle out) { out.putString("export", exportPending); super.onSaveInstanceState(out); }
    private void showChats() {
        if (agent == null) return;
        try {
            JSONObject data = new JSONObject(agent.conversationsJson()); JSONArray rows = data.getJSONArray("chats");
            String[] labels = new String[rows.length()];
            for (int i=0; i<rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                labels[i] = (row.getInt("id") == data.optInt("active") ? "● " : "") + row.getString("title");
            }
            new AlertDialog.Builder(this).setTitle("Saved conversations")
                .setItems(labels, (d,w) -> { try { rendered = null; agent.selectChat(rows.getJSONObject(w).getInt("id")); } catch (Exception e) { toast("Could not open chat"); } })
                .setPositiveButton("New chat", (d,w) -> { rendered = null; agent.newChat(); })
                .setNegativeButton("Close",null).show();
        } catch (Exception e) { toast("Could not load conversations"); }
    }
    private void toast(String message) { Toast.makeText(this,message,Toast.LENGTH_LONG).show(); }
    private void showMore() {
        new AlertDialog.Builder(this).setTitle("Conversation tools")
            .setItems(new String[]{"Export this chat as text", "Delete this conversation", "Clear all chats and memory", "About & privacy"}, (d,w) -> {
                if (agent == null) return;
                if (w == 0) {
                    exportPending = agent.exportText();
                    if (exportPending.isEmpty()) { toast("This conversation is empty"); return; }
                    Intent export = new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("text/plain").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,"OpenJarvis-chat.txt");
                    startActivityForResult(export, 10);
                } else if (w == 3) {
                    new AlertDialog.Builder(this).setTitle("OpenJarvis 0.2.0")
                        .setMessage("A private, text-only cloud chat workspace.\n\nKeys and drafts are encrypted with Android Keystore. Screenshots and recent-app previews are blocked. Chat history is stored in private app storage. Exported files are NOT encrypted: choose a safe location.\n\nYour provider receives messages, recent context and memory. No analytics, automatic cloud fallback, or embedded local model. Foreground tasks may still be stopped by Android.\n\nBuilt with OpenJarvis (Apache-2.0) and Chaquopy.")
                        .setPositiveButton("OK",null).show();
                } else {
                    new AlertDialog.Builder(this).setTitle(w == 1 ? "Delete this conversation?" : "Delete all chats and memory?")
                        .setMessage("This cannot be undone. API credentials are retained.").setNegativeButton("Cancel",null)
                        .setPositiveButton("Delete", (a,b) -> { rendered = null; if (w == 1) agent.deleteChat(); else { input.setText(""); saveDraft(); agent.clear(); } }).show();
                }
            }).setNegativeButton("Close",null).show();
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request,result,data);
        if (request == 10 && result == RESULT_OK && data != null && data.getData() != null && exportPending != null) {
            String text = exportPending; android.net.Uri uri = data.getData(); exportPending = null;
            new Thread(() -> {
                try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) throw new java.io.IOException();
                    out.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    runOnUiThread(() -> toast("Chat exported"));
                } catch (Exception e) { runOnUiThread(() -> toast("Could not export chat")); }
            }, "chat-export").start();
        } else if (request == 10) exportPending = null;
    }
    private void showSettings() {
        try { editSettings(new SecureConfig(this).load()); }
        catch (Exception e) { new AlertDialog.Builder(this).setMessage("Settings could not be decrypted. Saving new settings replaces the unreadable vault.").setPositiveButton("Continue", (d,w) -> editSettings(new JSONObject())).setNegativeButton("Cancel",null).show(); }
    }
    private void editSettings(JSONObject config) {
        LinearLayout form = new LinearLayout(this); form.setOrientation(LinearLayout.VERTICAL); form.setPadding(dp(20),dp(8),dp(20),dp(8));
        TextView note = new TextView(this); note.setText("Choose a provider, model and matching key. HTTPS API base URLs only (for example https://host/v1). A custom host receives your messages AND the selected provider key. Custom mode uses OpenAI protocol. Model availability depends on your account."); form.addView(note);
        Spinner provider = new Spinner(this); String[] providers = {"openai","anthropic","gemini","custom"};
        provider.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, providers));
        int initial = Math.max(0, Arrays.asList(providers).indexOf(config.optString("provider","openai")));
        provider.setSelection(initial); form.addView(provider);
        LinkedHashMap<String, EditText> fields = new LinkedHashMap<>();
        String[][] specs = {{"model","Model ID (required)"},{"endpoint","Custom API base URL (optional)"},{"OPENAI_API_KEY","OpenAI API key"},{"ANTHROPIC_API_KEY","Anthropic API key"},{"GEMINI_API_KEY","Gemini API key"},{"memory","Persistent memory: one fact per line (max 4000 characters)"}};
        for (String[] spec : specs) {
            TextView label = new TextView(this); label.setText(spec[1]); form.addView(label);
            EditText field = new EditText(this); label.setLabelFor(View.generateViewId()); field.setId(label.getLabelFor());
            field.setText(config.optString(spec[0], spec[0].equals("model") ? "gpt-4o-mini" : ""));
            field.setInputType(spec[0].endsWith("KEY") ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_CLASS_TEXT | (spec[0].equals("memory") ? InputType.TYPE_TEXT_FLAG_MULTI_LINE : InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD));
            field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(spec[0].equals("memory") ? 4000 : 2048)});
            field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO); form.addView(field); fields.put(spec[0],field);
        }
        final int[] previous = {initial};
        provider.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onNothingSelected(AdapterView<?> parent) { }
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (previous[0] == position) return;
                previous[0] = position;
                String[] models = {"gpt-4o-mini", "claude-sonnet-4-20250514", "gemini-2.5-flash", ""};
                fields.get("model").setText(models[position]); fields.get("endpoint").setText("");
            }
        });
        CheckBox reveal = new CheckBox(this); reveal.setText("Show API keys"); form.addView(reveal);
        reveal.setOnCheckedChangeListener((v,checked) -> {
            for (String key : new String[]{"OPENAI_API_KEY","ANTHROPIC_API_KEY","GEMINI_API_KEY"})
                fields.get(key).setTransformationMethod(checked ? null : android.text.method.PasswordTransformationMethod.getInstance());
        });
        ScrollView container = new ScrollView(this); container.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Workspace settings").setView(container).setNegativeButton("Cancel", null).setPositiveButton("Save",null).create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                JSONObject result = new JSONObject(config.toString()); result.put("provider", provider.getSelectedItem().toString());
                for (Map.Entry<String,EditText> entry : fields.entrySet()) result.put(entry.getKey(),entry.getValue().getText().toString().trim());
                if (result.getString("model").isEmpty()) { fields.get("model").setError("Enter a model ID"); return; }
                String endpoint = result.getString("endpoint");
                java.net.URI uri = endpoint.isEmpty() ? null : new java.net.URI(endpoint);
                if ((!endpoint.isEmpty() && (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null)) || (result.getString("provider").equals("custom") && endpoint.isEmpty())) {
                    fields.get("endpoint").setError("Enter an HTTPS API base URL without credentials, query or fragment"); return;
                }
                new SecureConfig(this).save(result); dialog.dismiss(); status.setText("Settings saved");
            } catch (Exception e) { toast("Could not save settings. Check the endpoint URL and try again."); }
        })); dialog.show();
    }
    @Override protected void onDestroy() { if (agent != null) agent.detach(); if (bound) unbindService(connection); super.onDestroy(); }
}
