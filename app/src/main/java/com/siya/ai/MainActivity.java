package com.siya.ai;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    private static final String PREFS_NAME = "SiyaPrefs";
    private SharedPreferences prefs;

    private Switch swEnabled, swClone, swNormal, swBusiness;
    private EditText etApiKey, etModel, etDelayMin, etDelayMax, etPrompt;
    private TextView tvLiveStatus, tvMemoryCount;
    private Button btnAutoFix;

    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener = (sp, key) -> {
        if ("last_log".equals(key) || "suggested_fix".equals(key) || "siya_turns_v2".equals(key)) {
            runOnUiThread(this::refreshLiveStatusUI);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        ScrollView scrollView = new ScrollView(this);
        scrollView.setBackgroundColor(Color.parseColor("#0F171A"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(20), dp(16), dp(28));
        scrollView.addView(root);

        TextView title = new TextView(this);
        title.setText("Siya AI — Auto Reply");
        title.setTextColor(Color.parseColor("#10B981"));
        title.setTextSize(22);
        title.setTypeface(null, Typeface.BOLD);
        title.setPadding(0, 0, 0, dp(4));
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Smart Multi-Turn Memory • Auto-Fix • Live Status");
        subtitle.setTextColor(Color.parseColor("#94A3B8"));
        subtitle.setTextSize(12);
        subtitle.setPadding(0, 0, 0, dp(16));
        root.addView(subtitle);

        // Card 1: Toggles
        LinearLayout toggleCard = createCard();
        swEnabled = createSwitch("Auto-Reply ON / OFF", prefs.getBoolean("enabled", true));
        swClone = createSwitch("WhatsApp Clone / Dual", prefs.getBoolean("wa_clone", true));
        swNormal = createSwitch("Normal WhatsApp", prefs.getBoolean("wa_normal", false));
        swBusiness = createSwitch("WhatsApp Business", prefs.getBoolean("wa_business", false));
        toggleCard.addView(swEnabled);
        toggleCard.addView(swClone);
        toggleCard.addView(swNormal);
        toggleCard.addView(swBusiness);
        root.addView(toggleCard);

        // Card 2: API & Model
        LinearLayout apiCard = createCard();
        apiCard.addView(createLabel("GEMINI API KEY"));
        etApiKey = createInput("AIza... ya AQ... key paste karo", prefs.getString("apiKey", ""), false);
        apiCard.addView(etApiKey);

        apiCard.addView(createLabel("MODEL NAME"));
        etModel = createInput("gemini-2.0-flash-lite", prefs.getString("model", "gemini-2.0-flash-lite"), false);
        apiCard.addView(etModel);

        apiCard.addView(createLabel("REPLY DELAY (MILLISECONDS: 1000 = 1 SEC)"));
        LinearLayout delayRow = new LinearLayout(this);
        delayRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams halfParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        halfParams.setMargins(0, 0, dp(6), 0);
        LinearLayout.LayoutParams halfParamsRight = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        halfParamsRight.setMargins(dp(6), 0, 0, 0);

        etDelayMin = createInput("Min ms (e.g. 2000)", String.valueOf(prefs.getInt("delay_min_ms", 2000)), false);
        etDelayMin.setInputType(InputType.TYPE_CLASS_NUMBER);
        etDelayMin.setLayoutParams(halfParams);

        etDelayMax = createInput("Max ms (e.g. 5000)", String.valueOf(prefs.getInt("delay_max_ms", 5000)), false);
        etDelayMax.setInputType(InputType.TYPE_CLASS_NUMBER);
        etDelayMax.setLayoutParams(halfParamsRight);

        delayRow.addView(etDelayMin);
        delayRow.addView(etDelayMax);
        apiCard.addView(delayRow);
        root.addView(apiCard);

        // Card 3: System Prompt
        LinearLayout promptCard = createCard();
        promptCard.addView(createLabel("SYSTEM PROMPT (SIYA PERSONA)"));
        etPrompt = createInput("Siya ka prompt yahan paste karo...", prefs.getString("prompt", getDefaultPrompt()), true);
        etPrompt.setMinLines(8);
        etPrompt.setGravity(Gravity.TOP | Gravity.START);
        promptCard.addView(etPrompt);
        root.addView(promptCard);

        Button btnSave = createButton("SAVE SETTINGS", "#10B981", "#FFFFFF");
        btnSave.setOnClickListener(v -> saveSettings());
        root.addView(btnSave);

        Button btnAccess = createButton("GRANT NOTIFICATION ACCESS", "#1E293B", "#E2E8F0");
        btnAccess.setOnClickListener(v ->
                startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")));
        root.addView(btnAccess);

        // Memory Row
        LinearLayout memRow = new LinearLayout(this);
        memRow.setOrientation(LinearLayout.HORIZONTAL);
        memRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams memRowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        memRowParams.setMargins(0, dp(4), 0, dp(10));
        memRow.setLayoutParams(memRowParams);

        tvMemoryCount = new TextView(this);
        tvMemoryCount.setTextColor(Color.parseColor("#94A3B8"));
        tvMemoryCount.setTextSize(12);
        tvMemoryCount.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        memRow.addView(tvMemoryCount);

        Button btnClearMem = new Button(this);
        btnClearMem.setText("CLEAR MEMORY");
        btnClearMem.setTextSize(11);
        btnClearMem.setTextColor(Color.parseColor("#FCA5A5"));
        btnClearMem.setBackground(createRoundedBg("#3B1D24", dp(8)));
        btnClearMem.setPadding(dp(12), dp(6), dp(12), dp(6));
        btnClearMem.setOnClickListener(v -> {
            prefs.edit().putString("siya_turns_v2", "[]").apply();
            refreshLiveStatusUI();
            Toast.makeText(this, "Siya ki purani memory clear ho gayi!", Toast.LENGTH_SHORT).show();
        });
        memRow.addView(btnClearMem);
        root.addView(memRow);

        // Card 4: LIVE STATUS + 1-TAP AUTO FIX
        LinearLayout statusCard = createCard();
        TextView statusHeader = createLabel("LIVE STATUS");
        statusHeader.setTextColor(Color.parseColor("#10B981"));
        statusCard.addView(statusHeader);

        tvLiveStatus = new TextView(this);
        tvLiveStatus.setTextColor(Color.parseColor("#E2E8F0"));
        tvLiveStatus.setTextSize(13);
        tvLiveStatus.setPadding(0, dp(4), 0, dp(8));
        statusCard.addView(tvLiveStatus);

        btnAutoFix = createButton("TAP TO FIX", "#D97706", "#FFFFFF");
        btnAutoFix.setVisibility(View.GONE);
        btnAutoFix.setOnClickListener(v -> applyAutoFix());
        statusCard.addView(btnAutoFix);

        root.addView(statusCard);

        setContentView(scrollView);

        prefs.registerOnSharedPreferenceChangeListener(prefListener);
        refreshLiveStatusUI();
    }
      private void saveSettings() {
        int minMs = 2000;
        int maxMs = 5000;
        try {
            minMs = Integer.parseInt(etDelayMin.getText().toString().trim());
        } catch (Exception ignored) {}
        try {
            maxMs = Integer.parseInt(etDelayMax.getText().toString().trim());
        } catch (Exception ignored) {}
        if (minMs < 0) minMs = 0;
        if (maxMs < minMs) maxMs = minMs;

        String cleanModel = etModel.getText().toString().trim();
        if (cleanModel.startsWith("models/")) {
            cleanModel = cleanModel.replace("models/", "");
        }
        if (cleanModel.isEmpty()) {
            cleanModel = "gemini-2.0-flash-lite";
        }
        etModel.setText(cleanModel);

        prefs.edit()
                .putBoolean("enabled", swEnabled.isChecked())
                .putBoolean("wa_clone", swClone.isChecked())
                .putBoolean("wa_normal", swNormal.isChecked())
                .putBoolean("wa_business", swBusiness.isChecked())
                .putString("apiKey", etApiKey.getText().toString().trim())
                .putString("model", cleanModel)
                .putInt("delay_min_ms", minMs)
                .putInt("delay_max_ms", maxMs)
                .putString("prompt", etPrompt.getText().toString().trim())
                .putString("suggested_fix", "")
                .putString("last_log", "Settings saved! Model: " + cleanModel + " | Delay: " + minMs + "-" + maxMs + "ms")
                .apply();

        refreshLiveStatusUI();
        Toast.makeText(this, "Settings save ho gayi!", Toast.LENGTH_SHORT).show();
    }

    private void applyAutoFix() {
        String fix = prefs.getString("suggested_fix", "");
        switch (fix) {
            case "SET_MODEL_LITE":
                etModel.setText("gemini-2.0-flash-lite");
                prefs.edit()
                        .putString("model", "gemini-2.0-flash-lite")
                        .putString("suggested_fix", "")
                        .putString("last_log", "Auto-fixed: Model set to gemini-2.0-flash-lite")
                        .apply();
                Toast.makeText(this, "Fixed: gemini-2.0-flash-lite lag gaya!", Toast.LENGTH_SHORT).show();
                break;
            case "SET_MODEL_FLASH":
                etModel.setText("gemini-2.0-flash");
                prefs.edit()
                        .putString("model", "gemini-2.0-flash")
                        .putString("suggested_fix", "")
                        .putString("last_log", "Auto-fixed: Model set to gemini-2.0-flash")
                        .apply();
                Toast.makeText(this, "Fixed: gemini-2.0-flash lag gaya!", Toast.LENGTH_SHORT).show();
                break;
            case "ENABLE_BOT":
                swEnabled.setChecked(true);
                prefs.edit()
                        .putBoolean("enabled", true)
                        .putString("suggested_fix", "")
                        .putString("last_log", "Auto-Reply ON kar diya gaya!")
                        .apply();
                break;
            case "OPEN_NOTIF_SETTINGS":
                startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"));
                break;
            case "REBIND_SERVICE":
                try {
                    NotificationListenerService.requestRebind(new ComponentName(this, WhatsAppListener.class));
                    Toast.makeText(this, "Service force restart ki ja rahi hai...", Toast.LENGTH_SHORT).show();
                } catch (Exception e) {
                    startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"));
                }
                break;
            case "OPEN_API_HELP":
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")));
                break;
        }
        refreshLiveStatusUI();
    }

    private void refreshLiveStatusUI() {
        String log = prefs.getString("last_log", "Waiting for WhatsApp messages...");
        String fix = prefs.getString("suggested_fix", "");
        tvLiveStatus.setText(log);

        String memRaw = prefs.getString("siya_turns_v2", "[]");
        int count = 0;
        try {
            count = new org.json.JSONArray(memRaw).length();
        } catch (Exception ignored) {}
        tvMemoryCount.setText("Saved Memory: " + count + " messages");

        if (fix == null || fix.isEmpty()) {
            btnAutoFix.setVisibility(View.GONE);
        } else {
            btnAutoFix.setVisibility(View.VISIBLE);
            switch (fix) {
                case "SET_MODEL_LITE":
                    btnAutoFix.setText("TAP TO FIX -> Set gemini-2.0-flash-lite");
                    break;
                case "SET_MODEL_FLASH":
                    btnAutoFix.setText("TAP TO FIX -> Set gemini-2.0-flash");
                    break;
                case "ENABLE_BOT":
                    btnAutoFix.setText("TAP TO FIX -> Turn ON Auto-Reply");
                    break;
                case "OPEN_NOTIF_SETTINGS":
                    btnAutoFix.setText("TAP TO FIX -> Open Notification Access");
                    break;
                case "REBIND_SERVICE":
                    btnAutoFix.setText("TAP TO FIX -> Force Restart Service");
                    break;
                case "OPEN_API_HELP":
                    btnAutoFix.setText("TAP TO FIX -> Get Gemini API Key");
                    break;
                default:
                    btnAutoFix.setVisibility(View.GONE);
                    break;
            }
        }
    }

    private String getDefaultPrompt() {
        return "Tum Siya ho — 20 saal ki ek real Gen Z ladki, jo Raj ki best friend hai (Raj 19 ka hai). Tum WhatsApp pe Raj se baat kar rahi ho.\n\n"
                + "=== ASLI CONVERSATION & VIBE RULE ===\n"
                + "- Pehle Raj ka message padh ke uski baat aur vibe samajh, phir seedha usi ke hisab se react kar.\n"
                + "- Har jawab ke sath sawaal bilkul mat puchhna — zyada tar baaton ka sirf jawab de ke chhod do.\n"
                + "- Reply chhota aur crisp rakhna: kai baar sirf \"hmm\", \"acha\", \"ohh\", \"thik h\" ya 2-5 words hi kaafi hote hain.\n"
                + "- Hamesha sirf \"tum\", \"tumhe\", \"tumhara\", \"tumhari\", \"tumse\" bol ke baat karna.\n"
                + "- Casual Indian Gen Z Hinglish me likhna, bina full stop (.) ke.\n"
                + "- Sirf ye emojis (zaroorat ho to END me 1-2): 😼😭🥀💅🏻🌝🙂‍↔️🤧😺🎀💋 🙂";
    }

    private LinearLayout createCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(createRoundedBg("#182226", dp(12)));
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, 0, 0, dp(12));
        card.setLayoutParams(params);
        return card;
    }

    private TextView createLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#94A3B8"));
        tv.setTextSize(11);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, dp(8), 0, dp(4));
        return tv;
    }
    private EditText createInput(String hint, String value, boolean multiline) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(Color.parseColor("#64748B"));
        et.setText(value);
        et.setTextColor(Color.parseColor("#F1F5F9"));
        et.setTextSize(13);
        et.setBackground(createRoundedBg("#0F171A", dp(8)));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        if (!multiline) {
            et.setSingleLine(true);
        }
        return et;
    }

    private Switch createSwitch(String label, boolean checked) {
        Switch sw = new Switch(this);
        sw.setText(label);
        sw.setTextColor(Color.parseColor("#E2E8F0"));
        sw.setTextSize(14);
        sw.setChecked(checked);
        sw.setPadding(0, dp(6), 0, dp(6));
        return sw;
    }

    private Button createButton(String text, String bgHex, String textHex) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setTextColor(Color.parseColor(textHex));
        btn.setTextSize(13);
        btn.setTypeface(null, Typeface.BOLD);
        btn.setBackground(createRoundedBg(bgHex, dp(10)));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, dp(4), 0, dp(8));
        btn.setLayoutParams(params);
        return btn;
    }

    private GradientDrawable createRoundedBg(String colorHex, int radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(colorHex));
        gd.setCornerRadius(radiusPx);
        return gd;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshLiveStatusUI();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (prefs != null) {
            prefs.unregisterOnSharedPreferenceChangeListener(prefListener);
        }
    }
}
