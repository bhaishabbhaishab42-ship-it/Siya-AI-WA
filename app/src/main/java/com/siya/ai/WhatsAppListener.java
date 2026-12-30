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
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class WhatsAppListener extends NotificationListenerService {
    private static final int MAX_MEMORY_MESSAGES = 120; // Long-term chat memory
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Random random = new Random();

    private String lastProcessedKey = "";
    private String lastSentReply = "";
    private long lastReplyTime = 0;
    private volatile boolean isReplying = false;

    private void logStatus(SharedPreferences prefs, String msg) {
        prefs.edit().putString("last_log", msg).apply();
    }

    // Current Date, Day, Year, Exact Time & Time Slot (subah/dopahar/sham/raat/late night)
    private String getLiveTimeContext() {
        Calendar cal = Calendar.getInstance();
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        String slot;
        if (hour >= 5 && hour < 12) slot = "subah (morning)";
        else if (hour >= 12 && hour < 16) slot = "dopahar (afternoon)";
        else if (hour >= 16 && hour < 20) slot = "sham (evening)";
        else if (hour >= 20 && hour < 24) slot = "raat (night)";
        else slot = "late night (so jaane ka time)";

        SimpleDateFormat sdf = new SimpleDateFormat("EEEE, dd MMMM yyyy, hh:mm a", Locale.ENGLISH);
        return sdf.format(new Date()) + " | Abhi " + slot + " chal rahi hai";
    }

    // Persistent Memory Load (app restart pe bhi yaad rahega)
    private JSONArray loadMemory(SharedPreferences prefs) {
        String raw = prefs.getString("siya_memory_v1", "[]");
        try {
            return new JSONArray(raw);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private void saveMemory(SharedPreferences prefs, JSONArray memory, String userMsg, String siyaReply) {
        try {
            memory.put("Raj: " + userMsg);
            memory.put("Siya: " + siyaReply);
            while (memory.length() > MAX_MEMORY_MESSAGES) {
                memory.remove(0);
            }
            prefs.edit().putString("siya_memory_v1", memory.toString()).apply();
        } catch (Exception ignored) {}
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
            logStatus(prefs, "PROBLEM: API Key khali hai.\nFIX: Google AI Studio se key paste karke SAVE SETTINGS dabao.");
            return;
        }

        Bundle extras = notification.extras;
        if (extras == null) return;

        CharSequence textObj = extras.getCharSequence(Notification.EXTRA_TEXT);
        if (textObj == null) return;
        String message = textObj.toString().trim();
        if (message.isEmpty()) return;

        String sender = extras.getString(Notification.EXTRA_TITLE, "User");

        // 1. Apna khud ka sent reply ignore karo (self-loop band)
        if (!lastSentReply.isEmpty() && message.equalsIgnoreCase(lastSentReply)) {
            return;
        }
        // 2. STRICT 1 MSG = 1 REPLY + 10 sec cooldown
        String msgKey = sender + "|" + message + "|" + notification.when;
        long now = System.currentTimeMillis();
        if (msgKey.equals(lastProcessedKey) || isReplying || (now - lastReplyTime) < 10000) {
            return;
        }

        Notification.Action replyAction = findReplyAction(notification);
        if (replyAction == null) {
            logStatus(prefs, "PROBLEM: '" + sender + "' ka msg mila par Reply button nahi mila.\nFIX: WhatsApp notification preview ON rakho.");
            return;
        }

        lastProcessedKey = msgKey;
        isReplying = true;

        String model = prefs.getString("model", "gemini-2.0-flash-lite").trim();
        if (model.isEmpty() || model.startsWith("llama") || model.startsWith("models/")) {
            model = "gemini-2.0-flash-lite";
        }
        logStatus(prefs, "Soch rahi hai (" + model + ")... msg: " + message);

        String basePrompt = prefs.getString("prompt", "Tum Siya ho, real ladki ki tarah 1-6 words me reply do.");
        String finalModel = model;

        executor.execute(() -> {
            try {
                String reply = callGeminiWithRetry(prefs, apiKey, finalModel, basePrompt, message);
                if (reply != null && !reply.isEmpty()) {
                    reply = cleanReplyAndMoveEmojisToEnd(reply);

                    // Real human typing delay (3 se 8 second random)
                    int delayMs = 3000 + random.nextInt(5000);
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException ignored) {}

                    sendReply(prefs, replyAction, reply, delayMs);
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

        if (textWithoutEmojis.isEmpty()) return String.join("", emojis);
        if (emojis.isEmpty()) return textWithoutEmojis;
        return textWithoutEmojis + " " + String.join("", emojis);
    }

    private String callGeminiWithRetry(SharedPreferences prefs, String apiKey, String model, String systemPrompt, String userMsg) {
        int maxRetries = 3;
        JSONArray memory = loadMemory(prefs);

        StringBuilder historyBlock = new StringBuilder();
        try {
            for (int i = 0; i < memory.length(); i++) {
                historyBlock.append(memory.getString(i)).append("\n");
            }
        } catch (Exception ignored) {}

        String timeContext = getLiveTimeContext();
        String antiRepeat = lastSentReply.isEmpty()
                ? ""
                : "\n(Ye exact reply dubara mat dena: \"" + lastSentReply + "\")";

        String fullPrompt = systemPrompt
                + "\n\n=== LIVE TIME & DATE ===\n" + timeContext
                + " (Agar koi festival/special day ho to naturally uska zikar kar sakti ho.)"
                + "\n\n=== STRICT OUTPUT RULE ==="
                + "\n- Sirf apna (Siya ka) 1 hi short WhatsApp reply dena (1 se 6 words)."
                + "\n- Raj ko hamesha 'tum' bol ke baat karna."
                + "\n- Kabhi Raj:/User:/Siya: ya next line/script mat likhna."
                + "\n- Emoji sirf message ke END me 1-2 lagana (beech me kabhi nahi)."
                + "\n- Full stop (.) mat lagana."
                + "\n\n=== PURANI CHAT MEMORY (" + memory.length() + " msgs) ===\n" + historyBlock.toString()
                + "Raj: " + userMsg
                + antiRepeat
                + "\nSiya:";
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
                JSONObject part = new JSONObject().put("text", fullPrompt);
                JSONObject content = new JSONObject().put("parts", new JSONArray().put(part));
                body.put("contents", new JSONArray().put(content));

                JSONObject genConfig = new JSONObject()
                        .put("maxOutputTokens", 40)
                        .put("temperature", 1.1)
                        .put("topP", 0.95)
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
                    logStatus(prefs, "Server busy (503) — Retry " + (attempt + 1) + "/" + maxRetries + "...");
                    Thread.sleep(2500);
                    continue;
                }

                if (code != 200) {
                    String hint = (code == 404)
                            ? "Model '" + model + "' nahi mila. Dusra model try karo."
                            : (code == 401 || code == 403)
                            ? "API Key galat hai. Dubara check karo."
                            : (code == 429)
                            ? "Free limit hit (429). Thoda ruk ke try karo."
                            : "Error " + code + " aaya hai.";
                    logStatus(prefs, "PROBLEM (Error " + code + ")\nFIX: " + hint);
                    return null;
                }

                JSONObject resp = new JSONObject(sb.toString());
                String replyText = resp.getJSONArray("candidates")
                        .getJSONObject(0)
                        .getJSONObject("content")
                        .getJSONArray("parts")
                        .getJSONObject(0)
                        .getString("text")
                        .trim();

                // Permanent memory mein save karo
                saveMemory(prefs, memory, userMsg, replyText);
                return replyText;
            } catch (Exception e) {
                if (attempt < maxRetries) {
                    try { Thread.sleep(2500); } catch (InterruptedException ignored) {}
                    continue;
                }
                logStatus(prefs, "PROBLEM: Network error (" + e.getMessage() + ")");
                return null;
            }
        }
        return null;
    }

    private void sendReply(SharedPreferences prefs, Notification.Action action, String replyText, int delayMs) {
        try {
            Intent intent = new Intent();
            Bundle bundle = new Bundle();
            for (RemoteInput input : action.getRemoteInputs()) {
                bundle.putCharSequence(input.getResultKey(), replyText);
            }
            RemoteInput.addResultsToIntent(action.getRemoteInputs(), intent, bundle);
            action.actionIntent.send(this, 0, intent);

            lastSentReply = replyText.trim();
            lastReplyTime = System.currentTimeMillis();
            logStatus(prefs, "SUCCESS (" + (delayMs / 1000.0) + "s delay): " + replyText);
        } catch (Exception e) {
            logStatus(prefs, "PROBLEM: Reply send nahi ho paya (" + e.getMessage() + ")");
        }
    }
}
