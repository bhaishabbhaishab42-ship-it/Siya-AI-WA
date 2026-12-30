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
    private String lastMessageKey = "";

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
        if (isWhatsApp && isClone && !prefs.getBoolean("wa_clone", true)) {
            logStatus(prefs, "Clone msg ignored (user=" + userHash + ")");
            return;
        }
        if (isWhatsApp && !isClone && !prefs.getBoolean("wa_normal", false)) {
            logStatus(prefs, "Normal WA msg ignored (user=" + userHash + ")");
            return;
        }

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
        String msgKey = sender + ":" + message + ":" + notification.when;
        if (msgKey.equals(lastMessageKey)) return;
        lastMessageKey = msgKey;

        Notification.Action replyAction = findReplyAction(notification);
        if (replyAction == null) {
            logStatus(prefs, "Msg mila (" + sender + ") par Reply button nahi mila");
            return;
        }

        String model = prefs.getString("model", "gemini-3.8-flash").trim();
        String prompt = prefs.getString("prompt", "Reply casually in 1-5 words.");

        logStatus(prefs, "Calling API for (" + sender + "): " + message);

        executor.execute(() -> {
            String reply = callGeminiWithRetry(prefs, apiKey, model, prompt, message);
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

    private String callGeminiWithRetry(SharedPreferences prefs, String apiKey, String model, String systemPrompt, String userMsg) {
        int maxRetries = 3;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                String urlStr = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent";
                URL url = new URL(urlStr);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("x-goog-api-key", apiKey);
                conn.setConnectTimeout(30000);
                conn.setReadTimeout(45000);
                conn.setDoOutput(true);

                JSONObject body = new JSONObject();
                JSONObject part = new JSONObject().put("text", systemPrompt + "\n\nUser: " + userMsg);
                JSONObject content = new JSONObject().put("parts", new JSONArray().put(part));
                body.put("contents", new JSONArray().put(content));

                JSONObject genConfig = new JSONObject().put("maxOutputTokens", 100);
                body.put("generationConfig", genConfig);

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

                if (code == 503 && attempt < maxRetries) {
                    logStatus(prefs, "Server busy (503). Retry " + (attempt + 1) + "/" + maxRetries + "...");
                    Thread.sleep(2500);
                    continue;
                }

                if (code != 200) {
                    String err = sb.toString();
                    if (err.length() > 160) err = err.substring(0, 160);
                    logStatus(prefs, "API Error " + code + ": " + err);
                    return null;
                }

                JSONObject resp = new JSONObject(sb.toString());
                return resp.getJSONArray("candidates")
                    .getJSONObject(0)
                    .getJSONObject("content")
                    .getJSONArray("parts")
                    .getJSONObject(0)
                    .getString("text")
                    .trim();
            } catch (Exception e) {
                if (attempt < maxRetries) {
                    logStatus(prefs, "Network slow. Retry " + (attempt + 1) + "/" + maxRetries + "...");
                    try { Thread.sleep(2500); } catch (InterruptedException ignored) {}
                    continue;
                }
                logStatus(prefs, "Exception: " + e.getMessage());
                return null;
            }
        }
        return null;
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
