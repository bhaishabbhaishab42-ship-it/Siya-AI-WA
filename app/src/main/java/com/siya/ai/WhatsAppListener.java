package com.siya.ai;

import android.app.Notification;
import android.app.RemoteInput;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class WhatsAppListener extends NotificationListenerService {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private String lastMsgText = "";
    private long lastReplyTime = 0;

    private void logStatus(SharedPreferences prefs, String msg) {
        prefs.edit().putString("last_log", msg).apply();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        String pkg = sbn.getPackageName();
        boolean isWhatsApp = "com.whatsapp".equals(pkg);
        boolean isBusiness = "com.whatsapp.w4b".equals(pkg);
        if (!isWhatsApp && !isBusiness) return;

        Notification notification = sbn.getNotification();
        if (notification == null) return;
        if ((notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;

        SharedPreferences prefs = getSharedPreferences("SiyaPrefs", MODE_PRIVATE);
        if (!prefs.getBoolean("enabled", true)) {
            logStatus(prefs, "Auto-Reply OFF hai");
            return;
        }

        int userHash = sbn.getUser() != null ? sbn.getUser().hashCode() : 0;
        boolean isClone = userHash != 0;

        if (isBusiness && !prefs.getBoolean("wa_business", false)) return;
        if (isWhatsApp && isClone && !prefs.getBoolean("wa_clone", true)) return;
        if (isWhatsApp && !isClone && !prefs.getBoolean("wa_normal", false)) return;

        String apiKey = prefs.getString("apiKey", "").trim();
        if (apiKey.isEmpty()) {
            logStatus(prefs, "Error: API Key khali hai");
            return;
        }

        Bundle extras = notification.extras;
        if (extras == null) return;

        CharSequence textObj = extras.getCharSequence(Notification.EXTRA_TEXT);
        if (textObj == null) return;
        String message = textObj.toString().trim();
        if (message.isEmpty()) return;

        String sender = extras.getString(Notification.EXTRA_TITLE, "User");

        // Strict duplicate & cooldown filter (1 msg = 1 reply only)
        String currentKey = sender + ":" + message;
        long now = System.currentTimeMillis();
        if (currentKey.equals(lastMsgText) && (now - lastReplyTime) < 15000) {
            return;
        }
        if ((now - lastReplyTime) < 4000) {
            return;
        }

        Notification.Action replyAction = findReplyAction(notification);
        if (replyAction == null) return;

        lastMsgText = currentKey;
        lastReplyTime = now;

        String model = prefs.getString("model", "llama-3.3-70b-versatile").trim();
        if (model.isEmpty() || model.startsWith("gemini")) {
            model = "llama-3.3-70b-versatile";
        }
        String prompt = prefs.getString("prompt", "Reply casually in 1-5 words.")
                + "\n\nSTRICT RULE: Reply in ONLY 1 very short line (1 to 6 words max). No paragraphs.";

        logStatus(prefs, "Calling Groq API for (" + sender + "): " + message);

        String finalModel = model;
        executor.execute(() -> {
            String reply = callGroq(prefs, apiKey, finalModel, prompt, message);
            if (reply != null && !reply.isEmpty()) {
                sendReply(prefs, replyAction, reply);
            }
        });
    }

    private Notification.Action findReplyAction(Notification notification) {
        if (notification.actions == null) return null;
        for (Notification.Action action : notification.actions) {
            if (action.getRemoteInputs() != null && action.getRemoteInputs().length > 0) {
                return action;
            }
        }
        return null;
    }

    private String callGroq(SharedPreferences prefs, String apiKey, String model, String systemPrompt, String userMsg) {
        try {
            URL url = new URL("https://api.groq.com/openai/v1/chat/completions");
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(30000);
            conn.setDoOutput(true);

            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content", systemPrompt));
            messages.put(new JSONObject().put("role", "user").put("content", userMsg));

            JSONObject body = new JSONObject();
            body.put("model", model);
            body.put("messages", messages);
            body.put("max_tokens", 35);
            body.put("temperature", 0.85);

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }

            int code = conn.getResponseCode();
            InputStream stream = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            BufferedReader br = new BufferedReader(new InputStreamReader(stream));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();

            if (code != 200) {
                String err = sb.toString();
                if (err.length() > 160) err = err.substring(0, 160);
                logStatus(prefs, "Groq Error " + code + ": " + err);
                return null;
            }

            JSONObject resp = new JSONObject(sb.toString());
            return resp.getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
                .trim();
        } catch (Exception e) {
            logStatus(prefs, "Exception: " + e.getMessage());
            return null;
        }
    }

    private void sendReply(SharedPreferences prefs, Notification.Action action, String replyText) {
        try {
            Intent intent = new Intent();
            Bundle bundle = new Bundle();
            for (RemoteInput input : action.getRemoteInputs()) {
                bundle.putCharSequence(input.getResultKey(), replyText);
            }
            RemoteInput.addResultsToIntent(action.getRemoteInputs(), intent, bundle);
            action.actionIntent.send(this, 0, intent);
            logStatus(prefs, "Reply sent: " + replyText);
        } catch (Exception e) {
            logStatus(prefs, "Send Error: " + e.getMessage());
        }
    }
}
