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
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class WhatsAppListener extends NotificationListenerService {
    private static final String PREFS_NAME = "SiyaPrefs";
    private static final String KEY_STATE_PREFIX = "siya_state_";
    private static final String KEY_MEM_PREFIX = "siya_mem_";
    private static final String KEY_RECENT_PREFIX = "siya_recent_";
    private static final String KEY_MOOD_PREFIX = "siya_mood_";
    private static final String KEY_EMOTION_PREFIX = "siya_emotion_";

    private static final int MAX_MEMORY_TURNS = 80;
    private static final long DEBOUNCE_MS = 3200L;          // Wait for multi-part messages
    private static final long MAX_BUFFER_WAIT_MS = 9000L;   // Max wait before forcing process
    private static final long FOLLOWUP_DELAY_MS = 40000L;   // 40-sec smart follow-up

    // PART 13: Explicit 9-State Conversation Machine
    public enum ConvState {
        IDLE, RECEIVING, WAITING, UNDERSTANDING, GENERATING, PENDING, PAUSED, RESUMED, ENDED
    }

    // Per-sender isolated session (PART 19 & PART 22)
    private static class ChatSession {
        String sender;
        ConvState state = ConvState.IDLE;
        final List<String> pendingBuffer = new ArrayList<>();
        long bufferFirstMsgTime = 0;
        long lastUserMsgTime = 0;
        long lastBotReplyTime = 0;
        String lastProcessedKey = "";
        String lastSentReply = "";
        boolean followUpSent = false;
        boolean isGenerating = false;
        Notification.Action lastReplyAction = null;
        ScheduledFuture<?> debounceFuture = null;
        int currentVersion = 0; // Cancels outdated replies if new msg arrives mid-generation
        ChatSession(String sender) { this.sender = sender; }
    }

    private final Map<String, ChatSession> sessions = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
    private final Random random = new Random();

    private void logStatus(SharedPreferences prefs, String msg, String errorCode, String suggestedFix) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.ENGLISH).format(new Date());
        prefs.edit()
                .putString("last_log", "[" + time + "] " + msg)
                .putString("last_error_code", errorCode == null ? "" : errorCode)
                .putString("suggested_fix", suggestedFix == null ? "" : suggestedFix)
                .apply();
    }

    private void logOk(SharedPreferences prefs, String msg) {
        logStatus(prefs, msg, "", "");
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        logOk(prefs, "SIYA ENGINE v2 CONNECTED (9-State + Buffer + Emotion)");
        startFollowUpWatcher();
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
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

    private ChatSession getSession(SharedPreferences prefs, String sender) {
        return sessions.computeIfAbsent(sender, s -> {
            ChatSession cs = new ChatSession(s);
            String savedState = prefs.getString(KEY_STATE_PREFIX + s, ConvState.IDLE.name());
            try { cs.state = ConvState.valueOf(savedState); } catch (Exception ignored) {}
            cs.lastBotReplyTime = prefs.getLong("last_bot_time_" + s, 0);
            cs.lastUserMsgTime = prefs.getLong("last_user_time_" + s, 0);
            return cs;
        });
    }

    private void setState(SharedPreferences prefs, ChatSession cs, ConvState newState) {
        if (cs.state != newState) {
            cs.state = newState;
            prefs.edit().putString(KEY_STATE_PREFIX + cs.sender, newState.name()).apply();
        }
    }

    // PART 06: Smart Self-Initiated Follow-Up Watcher
    private void startFollowUpWatcher() {
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                if (!prefs.getBoolean("enabled", true)) return;
                String apiKey = prefs.getString("apiKey", "").trim();
                if (apiKey.isEmpty()) return;

                // Quiet hours check (PART 05 & 23: 1 AM to 6 AM no auto follow-up)
                int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
                if (hour >= 1 && hour < 6) return;

                long now = System.currentTimeMillis();
                for (ChatSession cs : sessions.values()) {
                    if (cs.followUpSent || cs.isGenerating || cs.lastReplyAction == null) continue;
                    if (cs.state == ConvState.ENDED || cs.state == ConvState.PAUSED || cs.state == ConvState.WAITING) continue;
                    if (cs.lastBotReplyTime == 0 || (now - cs.lastBotReplyTime) < FOLLOWUP_DELAY_MS) continue;

                    final int versionSnapshot = cs.currentVersion;
                    cs.followUpSent = true;
                    cs.isGenerating = true;
                    setState(prefs, cs, ConvState.GENERATING);

                    executor.execute(() -> {
                        try {
                            String model = prefs.getString("model", "gemini-2.0-flash-lite").trim();
                            String basePrompt = prefs.getString("prompt", "Tum Siya ho.");
                            String trigger = "[SYSTEM: User ne 40 sec se reply nahi diya. Context dekh kar sirf 1 short, natural follow-up bhejo (2-4 words) jaise 'kidhr gye' ya 'kya kr rhe'.]";
                            String reply = callGemini(prefs, cs, apiKey, model, basePrompt, trigger, true, "gap=40s_followup");

                            // Cancel if user sent a new message while generating (PART 04)
                            if (cs.currentVersion != versionSnapshot || cs.state == ConvState.WAITING) return;

                            if (reply != null && !reply.isEmpty()) {
                                String cleaned = cleanReply(reply.split("\\|\\|")[0]);
                                if (!cleaned.isEmpty()) {
                                    sendSingleReply(prefs, cs, cs.lastReplyAction, cleaned, 0, true);
                                }
                            }
                        } finally {
                            cs.isGenerating = false;
                            if (cs.state == ConvState.GENERATING) setState(prefs, cs, ConvState.IDLE);
                        }
                    });
                }
            } catch (Exception ignored) {}
        }, 5, 5, TimeUnit.SECONDS);
    }
       @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        String pkg = sbn.getPackageName();
        if (!"com.whatsapp".equals(pkg) && !"com.whatsapp.w4b".equals(pkg)) return;

        Notification notification = sbn.getNotification();
        if (notification == null || (notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;

        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        if (!prefs.getBoolean("enabled", true)) return;

        int userHash = sbn.getUser() != null ? sbn.getUser().hashCode() : 0;
        boolean isClone = userHash != 0;
        boolean isBusiness = "com.whatsapp.w4b".equals(pkg);
        if (isBusiness && !prefs.getBoolean("wa_business", false)) return;
        if (!isBusiness && isClone && !prefs.getBoolean("wa_clone", true)) return;
        if (!isBusiness && !isClone && !prefs.getBoolean("wa_normal", false)) return;

        String apiKey = prefs.getString("apiKey", "").trim();
        if (apiKey.isEmpty()) {
            logStatus(prefs, "API Key missing.", "NO_KEY", "OPEN_API_HELP");
            return;
        }

        Bundle extras = notification.extras;
        if (extras == null) return;

        // Group chat check (PART 19)
        boolean isGroup = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false);
        if (isGroup && !prefs.getBoolean("reply_groups", false)) return;

        CharSequence textObj = extras.getCharSequence(Notification.EXTRA_TEXT);
        if (textObj == null) return;
        String message = textObj.toString().trim();
        if (message.isEmpty()) return;

        String sender = extras.getString(Notification.EXTRA_TITLE, "Unknown");
        if (sender.isEmpty()) sender = "Unknown";

        ChatSession cs = getSession(prefs, sender);

        // Ignore self-loop & duplicate notifications (PART 19 & 22)
        if (!cs.lastSentReply.isEmpty() && message.equalsIgnoreCase(cs.lastSentReply)) return;
        String msgKey = sender + "|" + message + "|" + notification.when;
        if (msgKey.equals(cs.lastProcessedKey)) return;

        Notification.Action replyAction = findReplyAction(notification);
        if (replyAction == null) return;

        long now = System.currentTimeMillis();
        cs.lastProcessedKey = msgKey;
        cs.lastReplyAction = replyAction;
        cs.currentVersion++; // Invalidates any in-flight outdated reply (PART 04)

        // Check conversation resume vs new
        if (cs.state == ConvState.PAUSED || cs.state == ConvState.ENDED) {
            setState(prefs, cs, ConvState.RESUMED);
        } else {
            setState(prefs, cs, ConvState.RECEIVING);
        }

        // Check bye/end intent to lock follow-up (PART 06 & 12)
        String lower = message.toLowerCase(Locale.ENGLISH);
        boolean isBye = lower.matches(".*\\b(bye|byy|byyy|gn|good\\s*night|tata|cya|ja\\s*rha|ja\\s*raha|so\\s*rha|so\\s*raha|nikal\\s*rha)\\b.*");
        cs.followUpSent = isBye;

        // PART 04: Message Buffering & Debounce Queue
        synchronized (cs.pendingBuffer) {
            if (cs.pendingBuffer.isEmpty()) cs.bufferFirstMsgTime = now;
            cs.pendingBuffer.add(message);
            cs.lastUserMsgTime = now;
            prefs.edit().putLong("last_user_time_" + sender, now).apply();

            if (cs.debounceFuture != null && !cs.debounceFuture.isDone()) {
                cs.debounceFuture.cancel(false);
            }

            long waited = now - cs.bufferFirstMsgTime;
            long delay = (waited >= MAX_BUFFER_WAIT_MS) ? 400L : DEBOUNCE_MS;
            if (isIncompleteMessage(message) && waited < MAX_BUFFER_WAIT_MS) {
                delay = Math.min(DEBOUNCE_MS + 1800L, MAX_BUFFER_WAIT_MS - waited);
            }

            setState(prefs, cs, ConvState.WAITING);
            final int scheduledVersion = cs.currentVersion;
            final boolean isEndMsg = isBye;

            cs.debounceFuture = scheduler.schedule(() -> {
                processBufferedMessages(prefs, cs, apiKey, scheduledVersion, isEndMsg);
            }, delay, TimeUnit.MILLISECONDS);
        }
        logOk(prefs, "Buffered (" + sender + "): " + message + " [Total: " + cs.pendingBuffer.size() + "]");
    }

    private boolean isIncompleteMessage(String msg) {
        String m = msg.toLowerCase(Locale.ENGLISH).trim();
        return m.matches(".*\\b(sun|sunn|ek\\s+baat|bataun|batau|actually|vaise|waise|wese|toh|aur|fir|phir|matlab|mtlb)$")
                || m.length() <= 3;
    }

    private void processBufferedMessages(SharedPreferences prefs, ChatSession cs, String apiKey, int scheduledVersion, boolean isEndMsg) {
        String combinedMsg;
        synchronized (cs.pendingBuffer) {
            if (cs.pendingBuffer.isEmpty()) return;
            combinedMsg = String.join(" | ", cs.pendingBuffer);
            cs.pendingBuffer.clear();
        }

        if (cs.currentVersion != scheduledVersion) return;

        cs.isGenerating = true;
        setState(prefs, cs, ConvState.UNDERSTANDING);

        String gapInfo = buildReplyGapInfo(cs, System.currentTimeMillis());
        String model = prefs.getString("model", "gemini-2.0-flash-lite").trim();
        if (model.isEmpty() || model.startsWith("llama") || model.startsWith("models/")) {
            model = "gemini-2.0-flash-lite";
        }
        String basePrompt = prefs.getString("prompt", "Tum Siya ho.");
        int minDelay = prefs.getInt("delay_min_ms", 900);
        int maxDelay = prefs.getInt("delay_max_ms", 3800);

        executor.execute(() -> {
            try {
                setState(prefs, cs, ConvState.GENERATING);
                String rawReply = callGemini(prefs, cs, apiKey, model, basePrompt, combinedMsg, false, gapInfo);

                // Re-validate latest message before sending (PART 04 & 18)
                if (cs.currentVersion != scheduledVersion) {
                    logOk(prefs, "Reply cancelled — new msg arrived (" + cs.sender + ")");
                    return;
                }

                if (rawReply != null && !rawReply.isEmpty()) {
                    // Check for [NO_REPLY] decision (PART 09 & 14)
                    if (rawReply.trim().equalsIgnoreCase("[NO_REPLY]")) {
                        setState(prefs, cs, isEndMsg ? ConvState.ENDED : ConvState.PAUSED);
                        return;
                    }

                    setState(prefs, cs, ConvState.PENDING);
                    String[] parts = rawReply.split("\\|\\|");
                    int sentCount = 0;
                    for (int i = 0; i < parts.length && sentCount < 2; i++) {
                        String cleaned = cleanReply(parts[i]);
                        if (cleaned.isEmpty()) continue;

                        int delayMs = (sentCount == 0)
                                ? calculateTypingDelay(cleaned, minDelay, maxDelay)
                                : calculateTypingDelay(cleaned, 850, 2100);

                        try { Thread.sleep(delayMs); } catch (InterruptedException ignored) {}
                        if (cs.currentVersion != scheduledVersion) return;

                        sendSingleReply(prefs, cs, cs.lastReplyAction, cleaned, delayMs, false);
                        sentCount++;
                    }
                    setState(prefs, cs, isEndMsg ? ConvState.ENDED : ConvState.IDLE);
                } else {
                    setState(prefs, cs, ConvState.PAUSED);
                }
            } finally {
                cs.isGenerating = false;
            }
        });
    }
    private Notification.Action findReplyAction(Notification notification) {
        if (notification.actions == null) return null;
        for (Notification.Action action : notification.actions) {
            if (action.getRemoteInputs() != null && action.getRemoteInputs().length > 0) return action;
        }
        return null;
    }

    // PART 05: Full Time-Gap Intelligence
    private String buildReplyGapInfo(ChatSession cs, long now) {
        if (cs.lastBotReplyTime == 0) return "gap=first_contact";
        long diffMin = (now - cs.lastBotReplyTime) / 60000L;
        if (diffMin < 1) return "gap=few_seconds (continue naturally)";
        if (diffMin <= 5) return "gap=" + diffMin + "m (normal continuation)";
        if (diffMin <= 30) return "gap=" + diffMin + "m (check context, may have paused)";
        if (diffMin <= 60) return "gap=" + diffMin + "m (acknowledge naturally if relevant)";
        if (diffMin <= 180) return "gap=" + (diffMin / 60) + "h (conversation resumed)";
        if (diffMin <= 720) return "gap=" + (diffMin / 60) + "h (fresh or resumed based on topic)";
        return "gap=1day+ (new conversation unless old topic explicitly resumed)";
    }

    private String getLiveTimeContext(SharedPreferences prefs) {
        Calendar cal = Calendar.getInstance();
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        String slot;
        if (hour >= 5 && hour < 12) slot = "MORNING (subah)";
        else if (hour >= 12 && hour < 17) slot = "AFTERNOON (dopahar)";
        else if (hour >= 17 && hour < 20) slot = "EVENING (sham - NEVER say good night)";
        else if (hour >= 20 && hour < 24) slot = "NIGHT (raat)";
        else slot = "LATE_NIGHT (adhi raat)";

        SimpleDateFormat sdf = new SimpleDateFormat("EEEE dd MMM yyyy hh:mm a", Locale.ENGLISH);
        return "Time=" + sdf.format(new Date()) + " | Slot=" + slot;
    }

    private int calculateTypingDelay(String text, int minMs, int maxMs) {
        int calc = 500 + (text.length() * (95 + random.nextInt(40)));
        if (calc < minMs) calc = minMs;
        return Math.min(calc, Math.max(maxMs, 4200));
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
        String cleanText = matcher.replaceAll("").replace(",", " ").replace(".", "").replaceAll("\\s+", " ").trim();

        // Safe Tu -> Tum grammar polish
        cleanText = cleanText.replaceAll("\\b(?i)tu\\b", "tum")
                .replaceAll("\\b(?i)tera\\b", "tumhara")
                .replaceAll("\\b(?i)teri\\b", "tumhari")
                .replaceAll("\\b(?i)tujhe\\b", "tumhe")
                .replaceAll("\\b(?i)tujhse\\b", "tumse");

        if (cleanText.isEmpty()) return String.join("", emojis);
        if (emojis.isEmpty()) return cleanText;
        return cleanText + " " + String.join("", emojis);
    }

    // PART 07 & 14: Per-Sender Memory + Anti-Repetition Tracker
    private JSONArray loadMemory(SharedPreferences prefs, String sender) {
        try { return new JSONArray(prefs.getString(KEY_MEM_PREFIX + sender, "[]")); }
        catch (Exception e) { return new JSONArray(); }
    }

    private void saveMemory(SharedPreferences prefs, String sender, JSONArray turns, String userMsg, String botReply) {
        try {
            if (userMsg != null && !userMsg.isEmpty()) {
                turns.put(new JSONObject().put("role", "user")
                        .put("parts", new JSONArray().put(new JSONObject().put("text", userMsg))));
            }
            turns.put(new JSONObject().put("role", "model")
                    .put("parts", new JSONArray().put(new JSONObject().put("text", botReply))));
            while (turns.length() > MAX_MEMORY_TURNS) turns.remove(0);
            prefs.edit().putString(KEY_MEM_PREFIX + sender, turns.toString()).apply();

            // Save last 5 replies for anti-repetition
            JSONArray recent = new JSONArray(prefs.getString(KEY_RECENT_PREFIX + sender, "[]"));
            recent.put(botReply);
            while (recent.length() > 5) recent.remove(0);
            prefs.edit().putString(KEY_RECENT_PREFIX + sender, recent.toString()).apply();
        } catch (Exception ignored) {}
    }

    private String callGemini(SharedPreferences prefs, ChatSession cs, String apiKey, String model, String basePrompt, String userMsg, boolean isFollowUp, String gapInfo) {
        JSONArray turns = loadMemory(prefs, cs.sender);
        JSONArray contents = new JSONArray();
        try {
            for (int i = 0; i < turns.length(); i++) contents.put(turns.getJSONObject(i));
            contents.put(new JSONObject().put("role", "user")
                    .put("parts", new JSONArray().put(new JSONObject().put("text", userMsg))));
        } catch (Exception ignored) {}

        String currentMood = prefs.getString(KEY_MOOD_PREFIX + cs.sender, "chill_friendly");
        String currentEmotion = prefs.getString(KEY_EMOTION_PREFIX + cs.sender, "neutral");
        String recentReplies = prefs.getString(KEY_RECENT_PREFIX + cs.sender, "[]");

        String sysInstruction = basePrompt
                + "\n\n[CORE ENGINE STATE]"
                + "\n- " + getLiveTimeContext(prefs) + " | " + gapInfo
                + "\n- Current Mood (long-term): " + currentMood + " | Last Emotion (short-term): " + currentEmotion
                + "\n- Recent replies (DO NOT repeat same phrases/emojis): " + recentReplies
                + "\n- Multi-msg: Use || only when 2 short natural bubbles fit best. Max 2 bubbles."
                + "\n- If no reply is needed (e.g., conversation naturally closed), output exactly [NO_REPLY]."
                + "\n- Understand sarcasm, Hinglish typos, indirect hints, and incomplete/multi-part messages (separated by |).";

        int maxRetries = 3;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent");
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("x-goog-api-key", apiKey);
                conn.setConnectTimeout(25000);
                conn.setReadTimeout(35000);
                conn.setDoOutput(true);

                JSONObject body = new JSONObject();
                body.put("system_instruction", new JSONObject()
                        .put("parts", new JSONArray().put(new JSONObject().put("text", sysInstruction))));
                body.put("contents", contents);
                body.put("generationConfig", new JSONObject()
                        .put("maxOutputTokens", 60)
                        .put("temperature", 0.72)
                        .put("topP", 0.9));

                JSONArray safety = new JSONArray();
                String[] cats = {
                        "HARM_CATEGORY_HARASSMENT", "HARM_CATEGORY_HATE_SPEECH",
                        "HARM_CATEGORY_SEXUALLY_EXPLICIT", "HARM_CATEGORY_DANGEROUS_CONTENT"
                };
                for (String c : cats) {
                    safety.put(new JSONObject().put("category", c).put("threshold", "BLOCK_NONE"));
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
                    Thread.sleep(2000);
                    continue;
                }
                if (code != 200) {
                    logStatus(prefs, "API Error " + code + " (" + model + ")", String.valueOf(code), "SET_MODEL_LITE");
                    return null;
                }

                JSONObject resp = new JSONObject(sb.toString());
                String replyText = resp.getJSONArray("candidates")
                        .getJSONObject(0).getJSONObject("content")
                        .getJSONArray("parts").getJSONObject(0)
                        .getString("text").trim();

                if (!replyText.equalsIgnoreCase("[NO_REPLY]")) {
                    saveMemory(prefs, cs.sender, turns, isFollowUp ? null : userMsg, replyText.replace("||", " "));
                }
                return replyText;
            } catch (Exception e) {
                if (attempt < maxRetries) {
                    try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
                    continue;
                }
                logStatus(prefs, "Network Error: " + e.getMessage(), "NET", "REBIND_SERVICE");
                return null;
            }
        }
        return null;
    }
    private void sendSingleReply(SharedPreferences prefs, ChatSession cs, Notification.Action action, String replyText, int delayMs, boolean isFollowUp) {
        try {
            Intent intent = new Intent();
            Bundle bundle = new Bundle();
            for (RemoteInput input : action.getRemoteInputs()) {
                bundle.putCharSequence(input.getResultKey(), replyText);
            }
            RemoteInput.addResultsToIntent(action.getRemoteInputs(), intent, bundle);
            action.actionIntent.send(this, 0, intent);

            long now = System.currentTimeMillis();
            cs.lastSentReply = replyText.trim();
            cs.lastBotReplyTime = now;
            prefs.edit().putLong("last_bot_time_" + cs.sender, now).apply();
            logOk(prefs, (isFollowUp ? "FOLLOW-UP" : "SENT (" + delayMs + "ms)") + " -> " + cs.sender + ": " + replyText);
        } catch (Exception e) {
            logStatus(prefs, "Send Error: " + e.getMessage(), "SEND_ERR", "OPEN_NOTIF_SETTINGS");
        }
    }
}
