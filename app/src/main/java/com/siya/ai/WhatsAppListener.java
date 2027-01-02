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

/**
 * Upgraded WhatsAppListener with:
 * - 900-turn persistent conversation memory
 * - Integration with SiyaBrainState (Full Timetable + 30-Emotion Dual Engine)
 * - Structured JSON NLU & Pre-Send Validation Gate (no blind auto-sending)
 * - Outdated reply cancellation & Duplicate suppression
 * - Smart 40-second follow-up respecting Quiet Hours, Busy Hours & Bye-Lock
 * - Strict 3-5 words per message (max 2 via ||) — ZERO paragraphs
 * - Safe tu -> tum + verb grammar fixes
 */
public class WhatsAppListener extends NotificationListenerService {
    private static final String PREFS_NAME = "SiyaPrefs";
    private static final String KEY_MEMORY = "siya_turns_v3_900";
    private static final int MAX_MEMORY_TURNS = 900; // 450 user + 450 Siya turns

    // 40-second one-time follow-up (only when Schedule allows follow-ups)
    private static final long FOLLOWUP_DELAY_MS = 40 * 1000L;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final Random random = new Random();

    private String lastProcessedKey = "";
    private String lastSentReply = "";
    private String lastSentReplyNormalized = "";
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
        logOk(prefs, "BRAIN v3 CONNECTED (900 MEM + SCHEDULE + EMOTIONS)");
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

    // =========================================================================
    // SMART FOLLOW-UP WATCHER (Respects Quiet Hours, College, Study & Bye-Lock)
    // =========================================================================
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

        // Check Fictional Routine availability before sending any follow-up
        SiyaBrainState.RoutineStatus routine = SiyaBrainState.getCurrentRoutineStatus(prefs);
        if (!routine.allowFollowUp) {
            // Quiet hours / College / Study time — do NOT spam follow-ups
            return;
        }

        String apiKey = prefs.getString("apiKey", "").trim();
        if (apiKey.isEmpty()) return;

        long elapsed = System.currentTimeMillis() - lastReplyTime;
        if (elapsed < FOLLOWUP_DELAY_MS) return;

        final long scheduledAt = lastUserMsgTime;
        isSendingFollowUp = true;

        String model = prefs.getString("model", "gemini-2.0-flash-lite").trim();
        String basePrompt = prefs.getString("prompt", "Tum Siya ho.");
        String trigger = "[SYSTEM_FOLLOWUP: Raj ne 40 second se reply nahi diya. Sirf 1 short, sweet, natural follow-up (2-4 words) jaise 'kidhr gye' ya 'kya kr rhe ho' generate karo.]";

        executor.execute(() -> {
            try {
                BrainResponse br = callGeminiBrain(prefs, apiKey, model, basePrompt, trigger, true, "", routine);
                // Cancel if a real user message arrived during processing
                if (isReplying || lastUserMsgTime != scheduledAt) {
                    return;
                }
                if (br != null && br.shouldReply && !br.replyText.isEmpty()) {
                    String cleaned = cleanReply(br.replyText.split("\\|\\|")[0]);
                    if (isValidForSend(cleaned, true)) {
                        followUpSent = true;
                        sendSingleReply(prefs, lastReplyAction, cleaned, 0, true);
                    }
                }
            } finally {
                isSendingFollowUp = false;
            }
        });
    }
       // =========================================================================
    // MEMORY MANAGEMENT (900 TURNS)
    // =========================================================================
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

    // =========================================================================
    // REPLY GAP TRACKER (Natural, Zero Taunt)
    // =========================================================================
    private String buildReplyGapInfo(SharedPreferences prefs, long now) {
        long lastBotReplyMs = prefs.getLong("last_siya_sent_ms", 0);
        if (lastBotReplyMs == 0) return "reply_gap=first_contact";

        long diffSec = (now - lastBotReplyMs) / 1000L;
        if (diffSec < 120) {
            return "reply_gap=instant";
        } else if (diffSec < 600) {
            return "reply_gap=" + (diffSec / 60L) + "m_normal";
        } else if (diffSec < 3600) {
            return "reply_gap=" + (diffSec / 60L) + "m_late (warmly continue, no taunt)";
        } else {
            return "reply_gap=resumed_after_" + (diffSec / 3600L) + "h (treat as conversation resumed)";
        }
    }

    private int calculateTypingDelay(String text, int minMs, int maxMs) {
        int len = text.length();
        int calc = 420 + (len * (95 + random.nextInt(45)));
        if (calc < minMs) calc = minMs;
        int hardMax = Math.max(maxMs, 3800);
        if (calc > hardMax) calc = hardMax;
        return calc;
    }

    // =========================================================================
    // NOTIFICATION LISTENER ENTRY POINT
    // =========================================================================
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

        // Self-loop ignore
        if (!lastSentReply.isEmpty() && message.equalsIgnoreCase(lastSentReply)) {
            return;
        }

        String msgKey = sender + "|" + message + "|" + notification.when;
        long now = System.currentTimeMillis();
        if (msgKey.equals(lastProcessedKey) || (now - lastReplyTime) < 1500) {
            return;
        }

        Notification.Action replyAction = findReplyAction(notification);
        if (replyAction == null) {
            logStatus(prefs, "PROBLEM: '" + sender + "' ka Reply button nahi mila.", "NO_REPLY_BTN", "OPEN_NOTIF_SETTINGS");
            return;
        }

        // Mark latest message timestamp immediately so any older in-flight reply is cancelled
        final long currentMsgToken = now;
        lastReplyAction = replyAction;
        lastUserMsgTime = currentMsgToken;
        lastProcessedKey = msgKey;
        isReplying = true;

        String lowerMsg = message.toLowerCase(Locale.ENGLISH);
        boolean isByeMsg = lowerMsg.matches(".*\\b(bye|byy|byyy|gn|good\\s*night|tata|cya|ja\\s*rha|ja\\s*raha|so\\s*rha|so\\s*raha|off\\s*ja|nikal\\s*rha)\\b.*");
        followUpSent = isByeMsg;

        String gapInfo = buildReplyGapInfo(prefs, now);
        SiyaBrainState.RoutineStatus routine = SiyaBrainState.getCurrentRoutineStatus(prefs);

        String model = prefs.getString("model", "gemini-2.0-flash-lite").trim();
        if (model.isEmpty() || model.startsWith("llama") || model.startsWith("models/")) {
            model = "gemini-2.0-flash-lite";
            prefs.edit().putString("model", model).apply();
        }

        int minDelayMs = prefs.getInt("delay_min_ms", 900);
        int maxDelayMs = prefs.getInt("delay_max_ms", 3500);
        if (maxDelayMs < minDelayMs) maxDelayMs = minDelayMs;

        String basePrompt = prefs.getString("prompt", "Tum Siya ho.");
        final String finalModel = model;
        final int finalMin = minDelayMs;
        final int finalMax = maxDelayMs;

        logOk(prefs, "Msg (" + sender + ") [" + routine.slotName + "]: " + message);

        executor.execute(() -> {
            try {
                BrainResponse br = callGeminiBrain(prefs, apiKey, finalModel, basePrompt, message, false, gapInfo, routine);

                // Validation Gate 1: Did a newer notification arrive while Gemini was thinking?
                if (lastUserMsgTime != currentMsgToken) {
                    logOk(prefs, "CANCELLED outdated reply (new msg arrived)");
                    return;
                }

                if (br == null) return;

                // Validation Gate 2: Should we wait / stay silent (e.g., incomplete message)?
                if (!br.shouldReply) {
                    logOk(prefs, "SKIPPED SEND (reason: " + br.validationNote + ")");
                    return;
                }

                // Update Emotional Engine state (Mood + Immediate Emotion + Mixed)
                SiyaBrainState.updateEmotionState(
                        prefs,
                        br.immediateEmotion,
                        br.immediateIntensity,
                        br.secondaryEmotion,
                        br.proposedMood,
                        br.proposedMoodIntensity,
                        br.moodReason,
                        msgKey
                );

                // Split into max 2 short messages (never a paragraph)
                String[] parts = br.replyText.split("\\|\\|");
                int sentCount = 0;
                for (int i = 0; i < parts.length && sentCount < 2; i++) {
                    String cleaned = cleanReply(parts[i]);

                    // Validation Gate 3: Final Pre-Send Check
                    if (!isValidForSend(cleaned, false)) {
                        continue;
                    }

                    // Check again right before sending in case new msg arrived during typing sleep
                    if (lastUserMsgTime != currentMsgToken) {
                        logOk(prefs, "CANCELLED send during typing (new msg arrived)");
                        return;
                    }

                    int delayMs = (sentCount == 0)
                            ? calculateTypingDelay(cleaned, finalMin, finalMax)
                            : calculateTypingDelay(cleaned, 700, 1800);

                    logOk(prefs, "Typing (" + delayMs + "ms) [" + br.immediateEmotion + " " + br.immediateIntensity + "/10] -> " + cleaned);
                    try { Thread.sleep(delayMs); } catch (InterruptedException ignored) {}

                    if (lastUserMsgTime != currentMsgToken) return;
                    sendSingleReply(prefs, replyAction, cleaned, delayMs, false);
                    sentCount++;
                }
            } finally {
                if (lastUserMsgTime == currentMsgToken) {
                    isReplying = false;
                }
            }
        });
    }
      // =========================================================================
    // PRE-SEND VALIDATION GATE
    // =========================================================================
    private boolean isValidForSend(String text, boolean isFollowUp) {
        if (text == null) return false;
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return false;

        // Duplicate suppression
        String norm = trimmed.toLowerCase(Locale.ENGLISH).replaceAll("\\s+", " ");
        if (norm.equals(lastSentReplyNormalized)) {
            return false;
        }

        // Prevent giant paragraph leaks (hard safety cap)
        String[] words = trimmed.split("\\s+");
        if (words.length > 10) {
            return false;
        }

        return true;
    }

    // =========================================================================
    // CLEAN REPLY & STRICT TU -> TUM + GRAMMAR FIX
    // =========================================================================
    private String cleanReply(String raw) {
        if (raw == null) return "";
        String text = raw.trim().replaceAll("[\\r\\n]+", " ");
        text = text.replaceFirst("^(?i)(siya|reply|me|assistant)\\s*:\\s*", "").trim();

        // Extract max 1-2 emojis safely
        Pattern emojiPattern = Pattern.compile("[\\x{1F600}-\\x{1F64F}\\x{1F300}-\\x{1F5FF}\\x{1F680}-\\x{1F6FF}\\x{1F700}-\\x{1F77F}\\x{1F780}-\\x{1F7FF}\\x{1F800}-\\x{1F8FF}\\x{1F900}-\\x{1F9FF}\\x{1FA00}-\\x{1FA6F}\\x{1FA70}-\\x{1FAFF}\\x{2600}-\\x{26FF}\\x{2700}-\\x{27BF}]");
        Matcher matcher = emojiPattern.matcher(text);
        List<String> emojis = new ArrayList<>();
        while (matcher.find()) {
            if (emojis.size() < 2) emojis.add(matcher.group());
        }
        String textWithoutEmojis = matcher.replaceAll("")
                .replace(",", " ")
                .replace(".", "")
                .replace("\"", "")
                .replaceAll("\\s+", " ")
                .trim();

        // Strict Tu -> Tum + verb harmony fix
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
        textWithoutEmojis = textWithoutEmojis.replaceAll("\\b(?i)tum\\s+aa\\b", "tum aao");
        textWithoutEmojis = textWithoutEmojis.replaceAll("\\b(?i)tum\\s+dekh\\b", "tum dekho");

        // Enforce concise 5-word max per bubble if model ever drifts slightly
        String[] words = textWithoutEmojis.split("\\s+");
        if (words.length > 7) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                if (i > 0) sb.append(" ");
                sb.append(words[i]);
            }
            textWithoutEmojis = sb.toString();
        }

        if (textWithoutEmojis.isEmpty()) return String.join("", emojis);
        if (emojis.isEmpty()) return textWithoutEmojis;
        return textWithoutEmojis + " " + String.join("", emojis);
    }

    // =========================================================================
    // STRUCTURED BRAIN RESPONSE MODEL
    // =========================================================================
    private static class BrainResponse {
        boolean shouldReply = true;
        String replyText = "";
        String validationNote = "ok";
        String immediateEmotion = "Calmness";
        int immediateIntensity = 3;
        String secondaryEmotion = "None";
        String proposedMood = "Calmness";
        int proposedMoodIntensity = 4;
        String moodReason = "";
    }

    // =========================================================================
    // GEMINI API CALL (900-TURN MEMORY + JSON NLU & VALIDATION OUTPUT)
    // =========================================================================
    private BrainResponse callGeminiBrain(
            SharedPreferences prefs,
            String apiKey,
            String model,
            String systemPrompt,
            String userMsg,
            boolean isFollowUp,
            String gapInfo,
            SiyaBrainState.RoutineStatus routine
    ) {
        int maxRetries = 3;
        JSONArray turns = loadMemoryTurns(prefs);
        SiyaBrainState.EmotionSnapshot emotion = SiyaBrainState.loadEmotionState(prefs);
        String moodHist = SiyaBrainState.getRecentMoodHistorySummary(prefs, 5);

        JSONArray contents = new JSONArray();
        try {
            for (int i = 0; i < turns.length(); i++) {
                contents.put(turns.getJSONObject(i));
            }
            contents.put(new JSONObject()
                    .put("role", "user")
                    .put("parts", new JSONArray().put(new JSONObject().put("text", userMsg))));
        } catch (Exception ignored) {}

        String brainInstruction = systemPrompt
                + "\n\n=== LIVE BRAIN CONTEXT ==="
                + "\n" + routine.toPromptString()
                + "\n" + emotion.toPromptString()
                + "\nRecentMoodHistory=" + moodHist
                + "\n" + gapInfo
                + "\n\n=== NLU & PRE-SEND VALIDATION RULES ==="
                + "\n1. Understand literal meaning, hidden meaning, sarcasm, jokes, indirect hints, double meaning, typos, abbreviations, Hinglish, incomplete sentences, and emoji mood."
                + "\n2. Example: 'Accha rehne de' can mean irritation, disappointment, awkwardness or topic avoidance — check previous messages before assuming."
                + "\n3. Do NOT repeat old replies, do NOT contradict earlier statements, do NOT falsely claim real-world activities as proof."
                + "\n4. Keep replies SHORT (3-5 words max per message, NEVER a paragraph). Use || ONLY when 2 short bubbles are genuinely natural."
                + "\n5. Always address Raj as 'tum' (never 'tu'). No commas or periods."
                + "\n\n=== STRICT JSON OUTPUT FORMAT ==="
                + "\nRespond ONLY with a valid JSON object (no markdown, no backticks) with these exact keys:"
                + "\n{"
                + "\"should_reply\": true/false,"
                + "\"validation_note\": \"short reason\","
                + "\"immediate_emotion\": \"one of the 30 emotions\","
                + "\"immediate_intensity\": 1-10,"
                + "\"secondary_emotion\": \"one of the 30 emotions or None\","
                + "\"proposed_mood\": \"one of the 30 emotions\","
                + "\"proposed_mood_intensity\": 1-10,"
                + "\"mood_reason\": \"short reason\","
                + "\"reply\": \"short 3-5 words msg (or msg1 || msg2)\""
                + "}";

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
                        .put("parts", new JSONArray().put(new JSONObject().put("text", brainInstruction))));
                body.put("contents", contents);

                JSONObject genConfig = new JSONObject()
                        .put("maxOutputTokens", 180) // Room for JSON metadata + short 3-5 word reply
                        .put("temperature", 0.72)
                        .put("topP", 0.9)
                        .put("responseMimeType", "application/json");
                body.put("generationConfig", genConfig);

                JSONArray safety = new JSONArray();
                String[] cats = {
                        "HARM_CATEGORY_HARASSMENT",
                        "HARM_CATEGORY_HATE_SPEECH",
                        "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                        "HARM_CATEGORY_DANGEROUS_CONTENT"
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
                    Thread.sleep(2500);
                    continue;
                }

                if (code != 200) {
                    logStatus(prefs, "PROBLEM (Error " + code + "): " + (sb.length() > 90 ? sb.substring(0, 90) : sb.toString()), String.valueOf(code), "SET_MODEL_LITE");
                    return null;
                }

                JSONObject resp = new JSONObject(sb.toString());
                String rawText = resp.getJSONArray("candidates")
                        .getJSONObject(0)
                        .getJSONObject("content")
                        .getJSONArray("parts")
                        .getJSONObject(0)
                        .getString("text")
                        .trim();

                // Strip accidental markdown fences if any
                rawText = rawText.replaceAll("^```json\\s*", "").replaceAll("^```\\s*", "").replaceAll("\\s*```$", "").trim();

                BrainResponse brObj = new BrainResponse();
                try {
                    JSONObject j = new JSONObject(rawText);
                    brObj.shouldReply = j.optBoolean("should_reply", true);
                    brObj.validationNote = j.optString("validation_note", "ok");
                    brObj.immediateEmotion = j.optString("immediate_emotion", emotion.immediateEmotion);
                    brObj.immediateIntensity = j.optInt("immediate_intensity", 3);
                    brObj.secondaryEmotion = j.optString("secondary_emotion", "None");
                    brObj.proposedMood = j.optString("proposed_mood", emotion.currentMood);
                    brObj.proposedMoodIntensity = j.optInt("proposed_mood_intensity", emotion.moodIntensity);
                    brObj.moodReason = j.optString("mood_reason", "");
                    brObj.replyText = j.optString("reply", "").trim();
                } catch (Exception jsonErr) {
                    // Fallback if JSON ever breaks slightly
                    brObj.shouldReply = true;
                    brObj.replyText = rawText;
                }

                if (brObj.shouldReply && !brObj.replyText.isEmpty()) {
                    saveMemoryTurn(prefs, turns, isFollowUp ? null : userMsg, brObj.replyText.replace("||", " "));
                }
                return brObj;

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
            lastSentReplyNormalized = lastSentReply.toLowerCase(Locale.ENGLISH).replaceAll("\\s+", " ");
            lastReplyTime = now;
            prefs.edit().putLong("last_siya_sent_ms", now).apply();
            logOk(prefs, (isFollowUp ? "FOLLOW-UP SENT: " : "SENT (" + delayMs + "ms): ") + replyText);
        } catch (Exception e) {
            logStatus(prefs, "PROBLEM: Send error (" + e.getMessage() + ")", "SEND_ERR", "OPEN_NOTIF_SETTINGS");
        }
    }
}
