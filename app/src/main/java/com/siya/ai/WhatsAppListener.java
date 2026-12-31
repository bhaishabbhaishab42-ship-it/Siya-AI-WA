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
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class WhatsAppListener extends NotificationListenerService {
    private static final String PREFS_NAME = "SiyaPrefs";
    private static final String KEY_MEMORY = "siya_turns_v2";
    private static final int MAX_MEMORY_TURNS = 100;

    // 40-second one-time follow-up
    private static final long FOLLOWUP_DELAY_MS = 40 * 1000L;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final Random random = new Random();

    private String lastProcessedKey = "";
    private String lastSentReply = "";
    private long lastReplyTime = 0;
    private volatile long lastUserMsgTime = 0;

    private volatile boolean isReplying = false;
    private volatile boolean isSendingFollowUp = false;
    private volatile boolean followUpSent = false;

    private Notification.Action lastReplyAction = null;

    private void logStatus(SharedPreferences prefs, String msg, String errorCode, String suggestedFix) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.ENGLISH).format(new Date());
        prefs.edit()
                .putString("last_log", "[" + time + "] " + msg)
                .putString("last_error_code", errorCode == null ? "" : errorCode)
                .putString("suggested_fix", suggestedFix == null ? "" : suggestedFix)
                .commit();
    }

    private void logOk(SharedPreferences prefs, String msg) {
        logStatus(prefs, msg, "", "");
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        logOk(prefs, "SERVICE CONNECTED & READY");
        startFollowUpWatcher();
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        logStatus(prefs, "Service disconnected — reconnecting...", "DISCONNECTED", "REBIND_SERVICE");
        try {
            requestRebind(new ComponentName(this, WhatsAppListener.class));
        } catch (Exception ignored) {}
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        scheduler.shutdownNow();
        executor.shutdownNow();
    }

    private void startFollowUpWatcher() {
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                checkAndSendFollowUp();
            } catch (Exception ignored) {}
        }, 5, 5, TimeUnit.SECONDS);
    }

    private void checkAndSendFollowUp() {
        if (isReplying || isSendingFollowUp || lastReplyAction == null || lastReplyTime == 0 || followUpSent) return;

        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        if (!prefs.getBoolean("enabled", true)) return;

        String apiKey = prefs.getString("apiKey", "").trim();
        if (apiKey.isEmpty()) return;

        long elapsed = System.currentTimeMillis() - lastReplyTime;
        if (elapsed < FOLLOWUP_DELAY_MS) return;

        final long scheduledAt = lastUserMsgTime;
        isSendingFollowUp = true;

        String model = prefs.getString("model", "gemini-2.0-flash-lite").trim();
        String basePrompt = prefs.getString("prompt", "Tum Siya ho.");
        String trigger = "[SYSTEM: Raj ne 40 second se reply nahi diya. Sirf 1 chhota natural follow-up bhejo (2-4 words) jaise 'kidhr gye' ya usi baat se juda short text.]";

        executor.execute(() -> {
            try {
                String reply = callGeminiMultiTurn(prefs, apiKey, model, basePrompt, trigger, true, "");
                if (isReplying || lastUserMsgTime != scheduledAt) {
                    return; // Beech me msg aa gaya to follow-up cancel
                }
                if (reply != null && !reply.isEmpty()) {
                    String cleaned = cleanReply(reply.split("\\|\\|")[0]);
                    if (!cleaned.isEmpty()) {
                        followUpSent = true;
                        sendSingleReply(prefs, lastReplyAction, cleaned, 0, true);
                    }
                }
            } finally {
                isSendingFollowUp = false;
            }
        });
    }

    // Complete Din/Raat + Slot + First-Message awareness
    private String getLiveTimeContext(SharedPreferences prefs, String gapInfo) {
        Calendar cal = Calendar.getInstance();
        int hour = cal.get(Calendar.HOUR_OF_DAY); // 0 to 23
        String slot;
        String detail;

        if (hour >= 5 && hour < 12) {
            slot = "MORNING";
            detail = "abhi SUBAH (din) hai — pehle msg pe 'good mrng' wish karo";
        } else if (hour >= 12 && hour < 17) {
            slot = "AFTERNOON";
            detail = "abhi DOPAHAR (din) hai — agar Raj 'sone ja raha hu' bole to ise DIN KI NEEND (nap) samjho, RAAT nahi";
        } else if (hour >= 17 && hour < 20) {
            slot = "EVENING";
            detail = "abhi SHAM hai — pehle msg pe evening vibe/wish do";
        } else if (hour >= 20 && hour < 24) {
            slot = "NIGHT";
            detail = "abhi RAAT hai — subah nahi";
        } else {
            slot = "LATE_NIGHT";
            detail = "abhi ADHI RAAT hai — subah nahi";
        }

        String today = new SimpleDateFormat("yyyy-MM-dd", Locale.ENGLISH).format(new Date());
        String slotKey = today + "_" + slot;
        String lastSlotKey = prefs.getString("last_time_slot_key", "");
        boolean isFirstMsgInSlot = !slotKey.equals(lastSlotKey);
        if (isFirstMsgInSlot) {
            prefs.edit().putString("last_time_slot_key", slotKey).apply();
        }

        SimpleDateFormat sdf = new SimpleDateFormat("EEEE hh:mm a", Locale.ENGLISH);
        String ctx = "Current time: " + sdf.format(new Date())
                + " | slot=" + slot + " (" + detail + ")"
                + " | first_msg_in_slot=" + isFirstMsgInSlot;
        if (gapInfo != null && !gapInfo.isEmpty()) {
            ctx += " | " + gapInfo;
        }
        return ctx;
    }

    // Track karta hai ki Raj ne kitni der baad reply diya
    private String buildReplyGapInfo(SharedPreferences prefs, long now) {
        long lastBotReplyMs = prefs.getLong("last_siya_sent_ms", 0);
        if (lastBotReplyMs == 0) return "";

        long diffSec = (now - lastBotReplyMs) / 1000L;
        if (diffSec < 120) {
            return "reply_gap=instant (abhi turant reply aaya)";
        } else if (diffSec < 600) {
            long mins = diffSec / 60L;
            return "reply_gap=" + mins + " min (thoda late reply aaya)";
        } else if (diffSec < 3600) {
            long mins = diffSec / 60L;
            return "reply_gap=" + mins + " min (kaafi der baad reply aaya — exact time mat bolo, bas natural react karo jaise 'ab yaad aayi' ya mood ke hisab se)";
        } else {
            long hrs = diffSec / 3600L;
            return "reply_gap=" + hrs + " hr+ (bohot der baad reply aaya — exact time mat bolo, natural react karo)";
        }
    }

    private int calculateTypingDelay(String text, int minMs, int maxMs) {
        int len = text.length();
        int calc = 450 + (len * (100 + random.nextInt(45)));
        if (calc < minMs) calc = minMs;
        int hardMax = Math.max(maxMs, 4000);
        if (calc > hardMax) calc = hardMax;
        return calc;
    }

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
            if (userMsg != null && !userMsg.isEmpty()) {
                JSONObject userTurn = new JSONObject()
                        .put("role", "user")
                        .put("parts", new JSONArray().put(new JSONObject().put("text", userMsg)));
                turns.put(userTurn);
            }
            JSONObject modelTurn = new JSONObject()
                    .put("role", "model")
                    .put("parts", new JSONArray().put(new JSONObject().put("text", siyaReply)));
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
            logStatus(prefs, "Auto-Reply OFF hai.", "OFF", "ENABLE_BOT");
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

        if (!lastSentReply.isEmpty() && message.equalsIgnoreCase(lastSentReply)) {
            return;
        }

        String msgKey = sender + "|" + message + "|" + notification.when;
        long now = System.currentTimeMillis();
        if (msgKey.equals(lastProcessedKey) || isReplying || (now - lastReplyTime) < 1800) {
            return;
        }

        Notification.Action replyAction = findReplyAction(notification);
        if (replyAction == null) {
            logStatus(prefs, "PROBLEM: '" + sender + "' ka Reply button nahi mila.", "NO_REPLY_BTN", "OPEN_NOTIF_SETTINGS");
            return;
        }

        String gapInfo = buildReplyGapInfo(prefs, now);

        lastReplyAction = replyAction;
        lastUserMsgTime = now;
        lastProcessedKey = msgKey;
        isReplying = true;

        String lowerMsg = message.toLowerCase(Locale.ENGLISH);
        boolean isByeMsg = lowerMsg.matches(".*\\b(bye|byy|byyy|gn|good\\s*night|tata|cya|ja\\s*rha|ja\\s*raha|so\\s*rha|so\\s*raha|off\\s*ja|nikal\\s*rha)\\b.*");
        followUpSent = isByeMsg;

        String model = prefs.getString("model", "gemini-2.0-flash-lite").trim();
        if (model.isEmpty() || model.startsWith("llama") || model.startsWith("models/")) {
            model = "gemini-2.0-flash-lite";
            prefs.edit().putString("model", model).apply();
        }

        int minDelayMs = prefs.getInt("delay_min_ms", 1000);
        int maxDelayMs = prefs.getInt("delay_max_ms", 3800);
        if (maxDelayMs < minDelayMs) maxDelayMs = minDelayMs;

        String basePrompt = prefs.getString("prompt", "Tum Siya ho.");
        String finalModel = model;
        int finalMin = minDelayMs;
        int finalMax = maxDelayMs;

        logOk(prefs, "Msg (" + sender + "): " + message + " -> Calling " + finalModel + "...");

        executor.execute(() -> {
            try {
                String reply = callGeminiMultiTurn(prefs, apiKey, finalModel, basePrompt, message, false, gapInfo);
                if (reply != null && !reply.isEmpty()) {
                    String[] parts = reply.split("\\|\\|");
                    int sentCount = 0;
                    for (int i = 0; i < parts.length && sentCount < 2; i++) {
                        String cleaned = cleanReply(parts[i]);
                        if (cleaned.isEmpty()) continue;

                        int delayMs = (sentCount == 0)
                                ? calculateTypingDelay(cleaned, finalMin, finalMax)
                                : calculateTypingDelay(cleaned, 800, 2000);

                        logOk(prefs, "Typing (" + delayMs + "ms)... -> " + cleaned);
                        try { Thread.sleep(delayMs); } catch (InterruptedException ignored) {}
                        sendSingleReply(prefs, replyAction, cleaned, delayMs, false);
                        sentCount++;
                    }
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

    private String cleanReply(String raw) {
        String text = raw.trim().replaceAll("\\n+", " ");
        text = text.replaceFirst("^(?i)(siya|reply|me|assistant)\\s*:\\s*", "").trim();

        Pattern emojiPattern = Pattern.compile("[\\x{1F600}-\\x{1F64F}\\x{1F300}-\\x{1F5FF}\\x{1F680}-\\x{1F6FF}\\x{1F700}-\\x{1F77F}\\x{1F780}-\\x{1F7FF}\\x{1F800}-\\x{1F8FF}\\x{1F900}-\\x{1F9FF}\\x{1FA00}-\\x{1FA6F}\\x{1FA70}-\\x{1FAFF}\\x{2600}-\\x{26FF}\\x{2700}-\\x{27BF}]");
        Matcher matcher = emojiPattern.matcher(text);
        List<String> emojis = new ArrayList<>();
        while (matcher.find()) {
            if (emojis.size() < 2) emojis.add(matcher.group());
        }
        String textWithoutEmojis = matcher.replaceAll("").replace(",", " ").replace(".", "").replaceAll("\\s+", " ").trim();

        // Safe Tu -> Tum + verb fix (no "chup chap" injection)
        textWithoutEmojis = textWithoutEmojis.replaceAll("\\b(?i)tu\\b", "tum");
        textWithoutEmojis = textWithoutEmojis.replaceAll("\\b(?i)tera\\b", "tumhara");
        textWithoutEmojis = textWithoutEmojis.replaceAll("\\b(?i)teri\\b", "tumhari");
        textWithoutEmojis = textWithoutEmojis.replaceAll("\\b(?i)tujhe\\b", "tumhe");
        textWithoutEmojis = textWithoutEmojis.replaceAll("\\b(?i)tujhse\\b", "tumse");
        textWithoutEmojis = textWithoutEmojis.replaceAll("\\b(?i)tum\\s+kar\\b", "tum karo");
        textWithoutEmojis = textWithoutEmojis.replaceAll("\\b(?i)tum\\s+ja\\b", "tum jao");
        textWithoutEmojis = textWithoutEmojis.replaceAll("\\b(?i)tum\\s+bol\\b", "tum bolo");
        textWithoutEmojis = textWithoutEmojis.replaceAll("\\b(?i)tum\\s+bata\\b", "tum batao");
        textWithoutEmojis = textWithoutEmojis.replaceAll("\\b(?i)tum\\s+sun\\b", "tum suno");

        if (textWithoutEmojis.isEmpty()) return String.join("", emojis);
        if (emojis.isEmpty()) return textWithoutEmojis;
        return textWithoutEmojis + " " + String.join("", emojis);
    }

    private String callGeminiMultiTurn(SharedPreferences prefs, String apiKey, String model, String systemPrompt, String userMsg, boolean isFollowUp, String gapInfo) {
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
                + "\n\n[HARD LIMIT: Sirf 3-4 words (max 5) per msg. Zaroorat ho to || se 2nd msg bhejo.]"
                + "\n[" + getLiveTimeContext(prefs, gapInfo) + "]";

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
                        .put("maxOutputTokens", 40)
                        .put("temperature", 0.7)
                        .put("topP", 0.9);
                body.put("generationConfig", genConfig);

                JSONArray safety = new JSONArray();
                String[] cats = {
                        "HARM_CATEGORY_HARASSMENT",
                        "HARM_CATEGORY_HATE_SPEECH",
                        "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                        "HARM_CATEGORY_DANGEROUS_CONTENT"
                };
                for (String c : cats) {
                    safety.put(new JSONObject().put("category", c).put("threshold", "BLOCK_ONLY_HIGH"));
                }
                body.put("safetySettings", safety);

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
                    Thread.sleep(2500);
                    continue;
                }

                if (code != 200) {
                    if (code == 404 || code == 400) {
                        logStatus(prefs, "PROBLEM (Error " + code + "): Model '" + model + "' nahi mila.", String.valueOf(code), "SET_MODEL_LITE");
                    } else if (code == 401 || code == 403) {
                        logStatus(prefs, "PROBLEM (Error " + code + "): API Key invalid hai.", String.valueOf(code), "OPEN_API_HELP");
                    } else if (code == 429) {
                        logStatus(prefs, "PROBLEM (Error 429): Free limit hit.", "429", "SET_MODEL_FLASH");
                    } else {
                        logStatus(prefs, "PROBLEM (Error " + code + "): " + (sb.length() > 90 ? sb.substring(0, 90) : sb.toString()), String.valueOf(code), "SET_MODEL_LITE");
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

                saveMemoryTurn(prefs, turns, isFollowUp ? null : userMsg, replyText.replace("||", " "));
                return replyText;
            } catch (Exception e) {
                if (attempt < maxRetries) {
                    try { Thread.sleep(2500); } catch (InterruptedException ignored) {}
                    continue;
                }
                logStatus(prefs, "PROBLEM: Network error (" + e.getMessage() + ")", "NET", "REBIND_SERVICE");
                return null;
            }
        }
        return null;
    }

    private void sendSingleReply(SharedPreferences prefs, Notification.Action action, String replyText, int delayMs, boolean isFollowUp) {
        try {
            Intent intent = new Intent();
            Bundle bundle = new Bundle();
            for (RemoteInput input : action.getRemoteInputs()) {
                bundle.putCharSequence(input.getResultKey(), replyText);
            }
            RemoteInput.addResultsToIntent(action.getRemoteInputs(), intent, bundle);
            action.actionIntent.send(this, 0, intent);

            long now = System.currentTimeMillis();
            lastSentReply = replyText.trim();
            lastReplyTime = now;
            prefs.edit().putLong("last_siya_sent_ms", now).apply();
            logOk(prefs, (isFollowUp ? "FOLLOW-UP SENT: " : "SENT (" + delayMs + "ms): ") + replyText);
        } catch (Exception e) {
            logStatus(prefs, "PROBLEM: Send error (" + e.getMessage() + ")", "SEND_ERR", "OPEN_NOTIF_SETTINGS");
        }
    }
}
