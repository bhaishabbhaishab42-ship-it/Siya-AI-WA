package com.siya.ai;

import android.app.Notification;
import android.app.RemoteInput;
import android.content.ComponentName;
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
    private static final String PREFS_NAME = "SiyaPrefs";
    private static final String KEY_MEMORY = "siya_turns_v2";
    private static final int MAX_MEMORY_TURNS = 120; // 60 user + 60 model messages permanent yaad rakhegi

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Random random = new Random();

    private String lastProcessedKey = "";
    private String lastSentReply = "";
    private long lastReplyTime = 0;
    private volatile boolean isReplying = false;

    // Instant LIVE STATUS update with exact timestamp + smart fix code for MainActivity button
    private void logStatus(SharedPreferences prefs, String msg, String errorCode, String suggestedFix) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.ENGLISH).format(new Date());
        String fullMsg = "[" + time + "] " + msg;
        prefs.edit()
                .putString("last_log", fullMsg)
                .putString("last_error_code", errorCode == null ? "" : errorCode)
                .putString("suggested_fix", suggestedFix == null ? "" : suggestedFix)
                .commit(); // commit() use kiya hai taaki turant UI pe show ho
    }

    private void logOk(SharedPreferences prefs, String msg) {
        logStatus(prefs, msg, "", "");
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        logOk(prefs, "SERVICE CONNECTED & READY — Siya sun rahi hai");
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        logStatus(prefs, "Service disconnect ho gayi — auto-reconnecting...", "DISCONNECTED", "REBIND_SERVICE");
        try {
            requestRebind(new ComponentName(this, WhatsAppListener.class));
        } catch (Exception ignored) {}
    }

    // Live Date, Day, Year, Exact Time & Time Slot (subah/dopahar/sham/raat/late night)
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
        return sdf.format(new Date()) + " | Time slot: " + slot;
    }

    // Real multi-turn memory load ({role: "user"|"model", parts: [{text: "..."}]})
    private JSONArray loadMemoryTurns(SharedPreferences prefs) {
        String raw = prefs.getString(KEY_MEMORY, "[]");
        try {
            return new JSONArray(raw);
        } catch (Exception e) {
            return new JSONArray();
        }
    }
    private void saveMemoryTurn(SharedPreferences prefs, JSONArray turns, String userMsg, String siyaReply) {
        try {
            JSONObject userTurn = new JSONObject()
                    .put("role", "user")
                    .put("parts", new JSONArray().put(new JSONObject().put("text", userMsg)));
            JSONObject modelTurn = new JSONObject()
                    .put("role", "model")
                    .put("parts", new JSONArray().put(new JSONObject().put("text", siyaReply)));

            turns.put(userTurn);
            turns.put(modelTurn);

            while (turns.length() > MAX_MEMORY_TURNS) {
                turns.remove(0);
            }
            prefs.edit().putString(KEY_MEMORY, turns.toString()).apply();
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

        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        if (!prefs.getBoolean("enabled", true)) {
            logStatus(prefs, "Auto-Reply OFF hai. Toggle ON karo.", "OFF", "ENABLE_BOT");
            return;
        }

        int userHash = sbn.getUser() != null ? sbn.getUser().hashCode() : 0;
        boolean isClone = userHash != 0;

        if (isBusiness && !prefs.getBoolean("wa_business", false)) return;
        if (isWhatsApp && isClone && !prefs.getBoolean("wa_clone", true)) return;
        if (isWhatsApp && !isClone && !prefs.getBoolean("wa_normal", false)) return;

        String apiKey = prefs.getString("apiKey", "").trim();
        if (apiKey.isEmpty()) {
            logStatus(prefs, "PROBLEM: API Key khali hai.", "NO_KEY", "OPEN_API_HELP");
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

        // 2. Strict 1 msg = 1 reply filter
        String msgKey = sender + "|" + message + "|" + notification.when;
        long now = System.currentTimeMillis();
        if (msgKey.equals(lastProcessedKey) || isReplying || (now - lastReplyTime) < 3000) {
            return;
        }

        Notification.Action replyAction = findReplyAction(notification);
        if (replyAction == null) {
            logStatus(prefs, "PROBLEM: '" + sender + "' ka msg mila par Reply button nahi mila.", "NO_REPLY_BTN", "OPEN_NOTIF_SETTINGS");
            return;
        }

        lastProcessedKey = msgKey;
        isReplying = true;

        String model = prefs.getString("model", "gemini-2.0-flash-lite").trim();
        if (model.isEmpty() || model.startsWith("llama") || model.startsWith("models/")) {
            model = "gemini-2.0-flash-lite";
            prefs.edit().putString("model", model).apply();
        }

        int minDelayMs = prefs.getInt("delay_min_ms", 2000);
        int maxDelayMs = prefs.getInt("delay_max_ms", 5000);
        if (maxDelayMs < minDelayMs) maxDelayMs = minDelayMs;

        String basePrompt = prefs.getString("prompt", "Tum Siya ho.");
        String finalModel = model;
        int finalMin = minDelayMs;
        int finalMax = maxDelayMs;

        logOk(prefs, "Msg mila (" + sender + "): " + message + " -> Soch rahi hai (" + finalModel + ")...");

        executor.execute(() -> {
            try {
                String reply = callGeminiMultiTurn(prefs, apiKey, finalModel, basePrompt, message);
                if (reply != null && !reply.isEmpty()) {
                    reply = cleanReplyAndMoveEmojisToEnd(reply);

                    int delayMs = finalMin + (finalMax > finalMin ? random.nextInt(finalMax - finalMin + 1) : 0);
                    if (delayMs > 0) {
                        logOk(prefs, "Typing (" + delayMs + "ms wait)... -> " + reply);
                        try { Thread.sleep(delayMs); } catch (InterruptedException ignored) {}
                    }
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
        // Beech ke emojis nikal ke sirf END mein lagata hai aur sirf 1 natural line rakhta hai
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

    private String callGeminiMultiTurn(SharedPreferences prefs, String apiKey, String model, String systemPrompt, String userMsg) {
        int maxRetries = 3;
        JSONArray turns = loadMemoryTurns(prefs);

        JSONArray contents = new JSONArray();
        try {
            for (int i = 0; i < turns.length(); i++) {
                contents.put(turns.getJSONObject(i));
            }
            contents.put(new JSONObject()
                    .put("role", "user")
                    .put("parts", new JSONArray().put(new JSONObject().put("text", userMsg))));
        } catch (Exception ignored) {}

        String fullSystemInstruction = systemPrompt
                + "\n\n[LIVE TIME]: " + getLiveTimeContext()
                + (lastSentReply.isEmpty() ? "" : "\n[ANTI-REPEAT]: Ye line dubara mat bolna -> \"" + lastSentReply + "\"")
                + "\n[FORMAT]: Sirf apna ek natural WhatsApp reply dena (context ke hisab se 1 word jaise 'hmm'/'achaa' ya 1-2 lines). Emoji sirf zaroorat ho to END me lagana. Full stop (.) mat lagana.";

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
                body.put("system_instruction", new JSONObject()
                        .put("parts", new JSONArray().put(new JSONObject().put("text", fullSystemInstruction))));
                body.put("contents", contents);

                JSONObject genConfig = new JSONObject()
                        .put("maxOutputTokens", 120)
                        .put("temperature", 1.1)
                        .put("topP", 0.95);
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
                    logStatus(prefs, "Server busy (503) — Retry " + (attempt + 1) + "/" + maxRetries + "...", "503", "SET_MODEL_LITE");
                    Thread.sleep(2500);
                    continue;
                }

                if (code != 200) {
                    if (code == 404 || code == 400) {
                        logStatus(prefs,
                                "PROBLEM (Error " + code + "): Model '" + model + "' nahi mila.\nNeeche 'FIX MODEL' button pe tap karo!",
                                String.valueOf(code),
                                "SET_MODEL_LITE");
                    } else if (code == 401 || code == 403) {
                        logStatus(prefs,
                                "PROBLEM (Error " + code + "): API Key invalid hai.\nGoogle AI Studio se nayi key paste karo.",
                                String.valueOf(code),
                                "OPEN_API_HELP");
                    } else if (code == 429) {
                        logStatus(prefs,
                                "PROBLEM (Error 429): Free limit hit.\nNeeche button tap karke lite model lagao.",
                                "429",
                                "SET_MODEL_FLASH");
                    } else {
                        logStatus(prefs,
                                "PROBLEM (Error " + code + "): " + (sb.length() > 90 ? sb.substring(0, 90) : sb.toString()),
                                String.valueOf(code),
                                "SET_MODEL_LITE");
                    }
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

                saveMemoryTurn(prefs, turns, userMsg, replyText);
                return replyText;
            } catch (Exception e) {
                if (attempt < maxRetries) {
                    logStatus(prefs, "Network slow — Retry " + (attempt + 1) + "/" + maxRetries + "...", "NET", "");
                    try { Thread.sleep(2500); } catch (InterruptedException ignored) {}
                    continue;
                }
                logStatus(prefs, "PROBLEM: Network error (" + e.getMessage() + ")", "NET", "REBIND_SERVICE");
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
            logOk(prefs, "SENT (" + delayMs + "ms / " + (delayMs / 1000.0) + "s): " + replyText);
        } catch (Exception e) {
            logStatus(prefs, "PROBLEM: Send error (" + e.getMessage() + ")", "SEND_ERR", "OPEN_NOTIF_SETTINGS");
        }
    }
}
