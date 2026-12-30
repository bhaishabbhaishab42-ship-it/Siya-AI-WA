package com.siya.ai;

import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;

public class MainActivity extends AppCompatActivity {
    private TextView statusText;
    private SharedPreferences prefs;

    private GradientDrawable cardBg(String hexColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(hexColor));
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    private GradientDrawable inputBg() {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor("#111B21"));
        gd.setCornerRadius(dp(12));
        gd.setStroke(dp(1), Color.parseColor("#2A3942"));
        return gd;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private LinearLayout.LayoutParams cardParams(int bottomMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        );
        lp.setMargins(0, 0, 0, dp(bottomMarginDp));
        return lp;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        prefs = getSharedPreferences("SiyaPrefs", MODE_PRIVATE);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0B141A"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(28), dp(18), dp(28));

        // Header
        TextView title = new TextView(this);
        title.setText("Siya AI");
        title.setTextSize(28);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(Color.parseColor("#E9EDEF"));
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("WhatsApp Auto-Responder • Smart Reply");
        subtitle.setTextSize(13);
        subtitle.setTextColor(Color.parseColor("#8696A0"));
        subtitle.setPadding(0, dp(2), 0, dp(20));
        root.addView(subtitle);

        // Toggle Card
        LinearLayout toggleCard = new LinearLayout(this);
        toggleCard.setOrientation(LinearLayout.VERTICAL);
        toggleCard.setBackground(cardBg("#1F2C34", 16));
        toggleCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        toggleCard.setLayoutParams(cardParams(14));

        Switch enableSwitch = new Switch(this);
        enableSwitch.setText("Enable Auto-Reply");
        enableSwitch.setTextSize(16);
        enableSwitch.setTypeface(null, Typeface.BOLD);
        enableSwitch.setTextColor(Color.parseColor("#E9EDEF"));
        enableSwitch.setChecked(prefs.getBoolean("enabled", true));
        toggleCard.addView(enableSwitch);
        root.addView(toggleCard);

        // WhatsApp Selection Card
        LinearLayout waCard = new LinearLayout(this);
        waCard.setOrientation(LinearLayout.VERTICAL);
        waCard.setBackground(cardBg("#1F2C34", 16));
        waCard.setPadding(dp(16), dp(14), dp(16), dp(10));
        waCard.setLayoutParams(cardParams(14));

        TextView waLabel = new TextView(this);
        waLabel.setText("TARGET WHATSAPP");
        waLabel.setTextSize(12);
        waLabel.setTypeface(null, Typeface.BOLD);
        waLabel.setTextColor(Color.parseColor("#00A884"));
        waLabel.setPadding(0, 0, 0, dp(8));
        waCard.addView(waLabel);

        ColorStateList cbTint = ColorStateList.valueOf(Color.parseColor("#00A884"));

        CheckBox cbNormal = new CheckBox(this);
        cbNormal.setText("Normal WhatsApp");
        cbNormal.setTextColor(Color.parseColor("#E9EDEF"));
        cbNormal.setButtonTintList(cbTint);
        cbNormal.setChecked(prefs.getBoolean("wa_normal", false));
        waCard.addView(cbNormal);

        CheckBox cbClone = new CheckBox(this);
        cbClone.setText("Clone / Dual WhatsApp");
        cbClone.setTextColor(Color.parseColor("#E9EDEF"));
        cbClone.setButtonTintList(cbTint);
        cbClone.setChecked(prefs.getBoolean("wa_clone", true));
        waCard.addView(cbClone);

        CheckBox cbBusiness = new CheckBox(this);
        cbBusiness.setText("WhatsApp Business");
        cbBusiness.setTextColor(Color.parseColor("#E9EDEF"));
        cbBusiness.setButtonTintList(cbTint);
        cbBusiness.setChecked(prefs.getBoolean("wa_business", false));
        waCard.addView(cbBusiness);
        root.addView(waCard);

        // API & Model Card
        LinearLayout apiCard = new LinearLayout(this);
        apiCard.setOrientation(LinearLayout.VERTICAL);
        apiCard.setBackground(cardBg("#1F2C34", 16));
        apiCard.setPadding(dp(16), dp(14), dp(16), dp(16));
        apiCard.setLayoutParams(cardParams(14));

        TextView apiLabel = new TextView(this);
        apiLabel.setText("GEMINI SETTINGS");
        apiLabel.setTextSize(12);
        apiLabel.setTypeface(null, Typeface.BOLD);
        apiLabel.setTextColor(Color.parseColor("#00A884"));
        apiLabel.setPadding(0, 0, 0, dp(10));
        apiCard.addView(apiLabel);

        EditText apiKeyInput = new EditText(this);
        apiKeyInput.setHint("Gemini API Key");
        apiKeyInput.setHintTextColor(Color.parseColor("#8696A0"));
        apiKeyInput.setTextColor(Color.parseColor("#E9EDEF"));
        apiKeyInput.setTextSize(14);
        apiKeyInput.setBackground(inputBg());
        apiKeyInput.setPadding(dp(14), dp(12), dp(14), dp(12));
        apiKeyInput.setText(prefs.getString("apiKey", ""));
        apiKeyInput.setLayoutParams(cardParams(10));
        apiCard.addView(apiKeyInput);

        EditText modelInput = new EditText(this);
        modelInput.setHint("Model (e.g. gemini-3.8-flash)");
        modelInput.setHintTextColor(Color.parseColor("#8696A0"));
        modelInput.setTextColor(Color.parseColor("#E9EDEF"));
        modelInput.setTextSize(14);
        modelInput.setBackground(inputBg());
        modelInput.setPadding(dp(14), dp(12), dp(14), dp(12));
        modelInput.setText(prefs.getString("model", "gemini-3.8-flash"));
        apiCard.addView(modelInput);
        root.addView(apiCard);

        // System Prompt Card
        LinearLayout promptCard = new LinearLayout(this);
        promptCard.setOrientation(LinearLayout.VERTICAL);
        promptCard.setBackground(cardBg("#1F2C34", 16));
        promptCard.setPadding(dp(16), dp(14), dp(16), dp(16));
        promptCard.setLayoutParams(cardParams(16));

        TextView promptLabel = new TextView(this);
        promptLabel.setText("SIYA PERSONA PROMPT");
        promptLabel.setTextSize(12);
        promptLabel.setTypeface(null, Typeface.BOLD);
        promptLabel.setTextColor(Color.parseColor("#00A884"));
        promptLabel.setPadding(0, 0, 0, dp(10));
        promptCard.addView(promptLabel);

        EditText promptInput = new EditText(this);
        promptInput.setHint("Siya ki personality aur rules yahan likh...");
        promptInput.setHintTextColor(Color.parseColor("#8696A0"));
        promptInput.setTextColor(Color.parseColor("#E9EDEF"));
        promptInput.setTextSize(14);
        promptInput.setGravity(Gravity.TOP | Gravity.START);
        promptInput.setBackground(inputBg());
        promptInput.setPadding(dp(14), dp(12), dp(14), dp(12));
        promptInput.setMinLines(5);
        promptInput.setText(prefs.getString("prompt", "You are Siya, replying casually on WhatsApp in 1-5 words in natural Hinglish. Never act like an AI."));
        promptCard.addView(promptInput);
        root.addView(promptCard);

        // Save Button
        Button saveBtn = new Button(this);
        saveBtn.setText("SAVE SETTINGS");
        saveBtn.setTextColor(Color.parseColor("#0B141A"));
        saveBtn.setTypeface(null, Typeface.BOLD);
        saveBtn.setBackground(cardBg("#00A884", 12));
        saveBtn.setPadding(0, dp(14), 0, dp(14));
        saveBtn.setLayoutParams(cardParams(10));
        saveBtn.setOnClickListener(v -> {
            prefs.edit()
                .putBoolean("enabled", enableSwitch.isChecked())
                .putBoolean("wa_normal", cbNormal.isChecked())
                .putBoolean("wa_clone", cbClone.isChecked())
                .putBoolean("wa_business", cbBusiness.isChecked())
                .putString("apiKey", apiKeyInput.getText().toString().trim())
                .putString("model", modelInput.getText().toString().trim())
                .putString("prompt", promptInput.getText().toString().trim())
                .apply();
            Toast.makeText(this, "Settings Saved!", Toast.LENGTH_SHORT).show();
        });
        root.addView(saveBtn);

        // Permission Button
        Button permBtn = new Button(this);
        permBtn.setText("GRANT NOTIFICATION ACCESS");
        permBtn.setTextColor(Color.parseColor("#E9EDEF"));
        permBtn.setTypeface(null, Typeface.BOLD);
        permBtn.setBackground(cardBg("#2A3942", 12));
        permBtn.setPadding(0, dp(14), 0, dp(14));
        permBtn.setLayoutParams(cardParams(16));
        permBtn.setOnClickListener(v ->
            startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        );
        root.addView(permBtn);

        // Status Card
        LinearLayout statusCard = new LinearLayout(this);
        statusCard.setOrientation(LinearLayout.VERTICAL);
        statusCard.setBackground(cardBg("#111B21", 12));
        statusCard.setPadding(dp(14), dp(12), dp(14), dp(12));

        TextView statusHeader = new TextView(this);
        statusHeader.setText("LIVE STATUS");
        statusHeader.setTextSize(11);
        statusHeader.setTypeface(null, Typeface.BOLD);
        statusHeader.setTextColor(Color.parseColor("#00A884"));
        statusHeader.setPadding(0, 0, 0, dp(4));
        statusCard.addView(statusHeader);

        statusText = new TextView(this);
        statusText.setTextSize(13);
        statusText.setTextColor(Color.parseColor("#D1D7DB"));
        statusText.setText(prefs.getString("last_log", "Waiting for message..."));
        statusCard.addView(statusText);
        root.addView(statusCard);

        scroll.addView(root);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (statusText != null && prefs != null) {
            statusText.setText(prefs.getString("last_log", "Waiting for message..."));
        }
    }
}
