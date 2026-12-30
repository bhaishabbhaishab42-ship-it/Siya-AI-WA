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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class WhatsAppListener extends NotificationListenerService {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private String lastProcessedKey = "";
    private volatile boolean isReplying = false;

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
            logStatus(prefs, "STATUS: Auto-Reply OFF hai. Toggle ON karo.");
            return;
        }

        int userHash = sbn.getUser() != null ? sbn.getUser().hashCode() : 0;
        boolean isClone = userHash != 0;

        if (isBusiness && !prefs.getBoolean("wa_business", false)) return;
        if (isWhatsApp && isClone && !prefs.getBoolean("wa_clone", true)) return;
        if (isWhatsApp && !isClone && !prefs.getBoolean("wa_normal", false)) return;

        String apiKey = prefs.getString("apiKey", "").trim();
        if (apiKey.isEmpty()) {
            logStatus(prefs, "PROBLEM: API Key khali hai.\nFIX: Google AI Studio se AIza... wali key paste karke SAVE SETTINGS dabao.");
            return;
        }
        if (apiKey.startsWith("gsk_")) {
            logStatus(prefs, "PROBLEM: Ye Groq ki key (gsk_...) hai, par code Gemini ka hai.\nFIX: Gemini ki AIza... wali key lagao.");
            return;
        }

        Bundle extras = notification.extras;
        if (extras == null) return;

        CharSequence textObj = extras.getCharSequence(Notification.EXTRA_TEXT);
        if (textObj == null) return;
        String message = textObj.toString().trim();
        if (message.isEmpty()) return;

        String sender = extras.getString(Notification.EXTRA_TITLE, "User");

        // STRICT 1 MSG = 1 REPLY (jab tak naya msg na aaye, dubara reply nahi degi)
        String msgKey = sender + "|" + message + "|" + notification.when;
        if (msgKey.equals(lastProcessedKey) || isReplying) {
            return;
        }

        Notification.Action replyAction = findReplyAction(notification);
        if (replyAction == null) {
            logStatus(prefs, "PROBLEM: '" + sender + "' ka msg mila par Reply button nahi mila.\nFIX: WhatsApp chat notification preview ON rakho.");
            return;
        }

        lastProcessedKey = msgKey;
        isReplying = true;

        String model = prefs.getString("model", "gemini-2.5-flash").trim();
        if (model.isEmpty() || model.startsWith("llama") || model.startsWith("models/")) {
            model = "gemini-2.5-flash";
            logStatus(prefs, "NOTE: Galat/khali model tha, auto-set: gemini-2.5-flash\nCalling API for (" + sender + "): " + message);
        } else {
            logStatus(prefs, "Calling Gemini (" + model + ") for (" + sender + "): " + message);
        }

        String prompt = prefs.getString("prompt", "Tum Siya ho, real ladki ki tarah 1-6 words me reply do.")
                + "\n\nSTRICT RULES:"
                + "\n- Sirf apna (Siya ka) 1 hi short WhatsApp reply dena (1 se 6 words)."
                + "\n- Raj ko hamesha 'tum' bol ke baat karna."
                + "\n- Kabhi Raj:/User:/Siya: ya next line/script mat likhna."
                + "\n- Emoji agar lagana ho to sirf message ke END me 1-2 lagana, beech me bilkul nahi."
                + "\n- Full stop (.) mat lagana.";

        String finalModel = model;
        executor.execute(() -> {
            try {
                String reply = callGeminiWithRetry(prefs, apiKey, finalModel, prompt, message);
                if (reply != null && !reply.isEmpty()) {
                    reply = cleanReplyAndMoveEmojisToEnd(reply);
                    sendReply(prefs, replyAction, reply);
                }
            } finally {
                isReplying = false;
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

    // Beech ke emojis hata ke sirf END mein lagata hai aur sirf 1 line rakhta hai
    private String cleanReplyAndMoveEmojisToEnd(String raw) {
        String text = raw.trim();
        if (text.contains("\n")) {
            text = text.split("\n")[0].trim();
        }
        text = text.replaceFirst("^(?i)(siya|reply|me|assistant)\\s*:\\s*", "").trim();

        Pattern emojiPattern = Pattern.compile("[\\x{1F600}-\\x{1F64F}\\x{1F300}-\\x{1F5FF}\\x{1F680}-\\x{1F6FF}\\x{1F700}-\\x{1F77F}\\x{1F780}-\\x{1F7FF}\\x{1F800}-\\x{1F8FF}\\x{1F900}-\\x{1F9FF}\\x{1FA00}-\\x{1FA6F}\\x{1FA70}-\\x{1FAFF}\\x{2600}-\\x{26FF}\\x{2700}-\\x{27BF}]");
        Matcher matcher = emojiPattern.matcher(text);
        List<String> emojis = new ArrayList<>();
        while (matcher.find()) {
            if (emojis.size() < 2) emojis.add(matcher.group());
        }
        String textWithoutEmojis = matcher.replaceAll("").replaceAll("\\s+", " ").trim();
        if (textWithoutEmojis.endsWith(".")) {
            textWithoutEmojis = textWithoutEmojis.substring(0, textWithoutEmojis.length() - 1).trim();
        }

        if (textWithoutEmojis.isEmpty()) {
            return String.join("", emojis);
        }
        if (emojis.isEmpty()) {
            return textWithoutEmojis;
        }
        return textWithoutEmojis + " " + String.join("", emojis);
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
                conn.setConnectTimeout(25000);
                conn.setReadTimeout(35000);
                conn.setDoOutput(true);

                JSONObject body = new JSONObject();
                JSONObject part = new JSONObject().put("text", systemPrompt + "\n\nRaj: " + userMsg);
                JSONObject content = new JSONObject().put("parts", new JSONArray().put(part));
                body.put("contents", new JSONArray().put(content));

                JSONObject genConfig = new JSONObject()
                        .put("maxOutputTokens", 35)
                        .put("temperature", 0.9)
                        .put("stopSequences", new JSONArray().put("\n").put("Raj:").put("User:").put("Siya:"));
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
                    logStatus(prefs, "Server busy (503) — Retry " + (attempt + 1) + "/" + maxRetries + " chal raha hai...");
                    Thread.sleep(2500);
                    continue;
                }

                if (code != 200) {
                    String hint;
                    if (code == 400) {
                        hint = "Model box me sirf 'gemini-2.5-flash' likho (bina space ya 'models/' ke).";
                    } else if (code == 401 || code == 403) {
                        hint = "API Key galat ya expire hai. Google AI Studio se AIza... key dubara daalo.";
                    } else if (code == 404) {
                        hint = "Model '" + model + "' nahi mila. FIX: Model box me 'gemini-2.5-flash' lagao.";
                    } else if (code == 429) {
                        hint = "Free limit khatam ho gayi (429). FIX: Thoda ruk ke try karo ya nayi key lagao.";
                    } else if (code == 503) {
                        hint = "Google server busy hai (503). FIX: 1-2 min ruk ke msg bhejo ya Groq switch karo.";
                    } else {
                        hint = "Response check karo: " + (sb.length() > 80 ? sb.substring(0, 80) : sb.toString());
                    }
                    logStatus(prefs, "PROBLEM (Error " + code + ")\nFIX: " + hint);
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
                    logStatus(prefs, "Network slow hai — Retry " + (attempt + 1) + "/" + maxRetries + "...");
                    try { Thread.sleep(2500); } catch (InterruptedException ignored) {}
                    continue;
                }
                logStatus(prefs, "PROBLEM: Internet/Network error (" + e.getMessage() + ")\nFIX: Net speed check karo (Airplane mode ON/OFF).");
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
            logStatus(prefs, "SUCCESS: Reply sent -> " + replyText);
        } catch (Exception e) {
            logStatus(prefs, "PROBLEM: Reply send nahi ho paya (" + e.getMessage() + ")\nFIX: Notification Access OFF karke wapas ON karo.");
        }
    }
}
