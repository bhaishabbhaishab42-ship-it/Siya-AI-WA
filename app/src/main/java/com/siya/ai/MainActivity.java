package com.siya.ai;

import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.provider.Settings;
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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        prefs = getSharedPreferences("SiyaPrefs", MODE_PRIVATE);

        ScrollView scroll = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(48, 64, 48, 64);

        TextView title = new TextView(this);
        title.setText("Siya AI - AutoResponder");
        title.setTextSize(22);
        title.setPadding(0, 0, 0, 24);
        layout.addView(title);

        Switch enableSwitch = new Switch(this);
        enableSwitch.setText("Enable Auto-Reply");
        enableSwitch.setChecked(prefs.getBoolean("enabled", true));
        enableSwitch.setPadding(0, 0, 0, 24);
        layout.addView(enableSwitch);

        TextView waLabel = new TextView(this);
        waLabel.setText("Kis WhatsApp pe reply karna hai?");
        waLabel.setTextSize(15);
        waLabel.setPadding(0, 8, 0, 8);
        layout.addView(waLabel);

        CheckBox cbNormal = new CheckBox(this);
        cbNormal.setText("Normal WhatsApp");
        cbNormal.setChecked(prefs.getBoolean("wa_normal", false));
        layout.addView(cbNormal);

        CheckBox cbClone = new CheckBox(this);
        cbClone.setText("Clone / Dual WhatsApp");
        cbClone.setChecked(prefs.getBoolean("wa_clone", true));
        layout.addView(cbClone);

        CheckBox cbBusiness = new CheckBox(this);
        cbBusiness.setText("WhatsApp Business");
        cbBusiness.setChecked(prefs.getBoolean("wa_business", false));
        cbBusiness.setPadding(0, 0, 0, 24);
        layout.addView(cbBusiness);

        EditText apiKeyInput = new EditText(this);
        apiKeyInput.setHint("Gemini API Key");
        apiKeyInput.setText(prefs.getString("apiKey", ""));
        layout.addView(apiKeyInput);

        EditText modelInput = new EditText(this);
        modelInput.setHint("Model (e.g. gemini-2.5-flash-lite)");
        modelInput.setText(prefs.getString("model", "gemini-2.5-flash-lite"));
        layout.addView(modelInput);

        EditText promptInput = new EditText(this);
        promptInput.setHint("System Prompt (Siya's personality)");
        promptInput.setText(prefs.getString("prompt", "You are Siya, replying casually on WhatsApp in 1-5 words in natural Hinglish. Never act like an AI."));
        promptInput.setMinLines(4);
        layout.addView(promptInput);

        Button saveBtn = new Button(this);
        saveBtn.setText("Save Settings");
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
            Toast.makeText(this, "Saved!", Toast.LENGTH_SHORT).show();
        });
        layout.addView(saveBtn);

        Button permBtn = new Button(this);
        permBtn.setText("Grant Notification Access");
        permBtn.setOnClickListener(v ->
            startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        );
        layout.addView(permBtn);

        statusText = new TextView(this);
        statusText.setPadding(0, 32, 0, 16);
        statusText.setTextSize(13);
        statusText.setText("Status: " + prefs.getString("last_log", "Waiting for message..."));
        layout.addView(statusText);

        scroll.addView(layout);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (statusText != null && prefs != null) {
            statusText.setText("Status: " + prefs.getString("last_log", "Waiting for message..."));
        }
    }
}
