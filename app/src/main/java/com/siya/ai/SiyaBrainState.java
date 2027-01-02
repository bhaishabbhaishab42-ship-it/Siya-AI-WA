package com.siya.ai;

import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * SiyaBrainState:
 * Handles:
 * 1. Fictional Life Schedule / Timetable (Weekday, Weekend, Holiday, Irregular Days)
 * 2. Availability & Quiet Hours logic (controls 40s follow-up permission)
 * 3. Dual Emotional Engine (Long-term Mood vs Short-term Immediate Emotion + Mixed Emotions)
 * 4. Emotion Intensity (1-10), Mood Decay/Recovery, Mood Reason & Mood History
 * 5. Schedule Update History (old routine is never blindly assumed as current)
 */
public class SiyaBrainState {

    private static final String KEY_EMOTION_STATE = "siya_emotion_state_v1";
    private static final String KEY_MOOD_HISTORY = "siya_mood_history_v1";
    private static final String KEY_SCHEDULE_CONFIG = "siya_schedule_config_v1";
    private static final String KEY_SCHEDULE_HISTORY = "siya_schedule_history_v1";
    private static final String KEY_LAST_EVENT_SIG = "siya_last_event_sig_v1";

    private static final int MAX_MOOD_HISTORY = 50;
    private static final int MAX_SCHEDULE_HISTORY = 20;

    // Exact 30 supported emotions
    public static final Set<String> VALID_EMOTIONS = new HashSet<>(Arrays.asList(
            "Happiness", "Sadness", "Anger", "Irritation", "Excitement",
            "Nervousness", "Shyness", "Curiosity", "Confusion", "Disappointment",
            "Loneliness", "Boredom", "Relief", "Surprise", "Fear",
            "Empathy", "Affection", "Playfulness", "Sarcasm", "Frustration",
            "Guilt", "Embarrassment", "Nostalgia", "Gratitude", "Confidence",
            "Awkwardness", "Calmness", "Stress", "Suspicion", "Hopefulness"
    ));

    // =========================================================================
    // SCHEDULE / ROUTINE DATA CLASS
    // =========================================================================
    public static class RoutineStatus {
        public String slotName;          // e.g., SLEEP_TIME, COLLEGE_HOURS, FREE_TIME
        public String availability;      // FREE, LIMITED, BUSY, QUIET_HOURS
        public String conversationalHint;// Guidance for fictional character consistency
        public boolean allowFollowUp;    // False during busy/college/study/sleep hours
        public boolean isWeekend;
        public boolean isHoliday;
        public boolean isIrregularDay;
        public String realClockFormatted;

        public String toPromptString() {
            return "ActualClock=" + realClockFormatted
                    + " | FictionalRoutineSlot=" + slotName
                    + " | Availability=" + availability
                    + " | Weekend=" + isWeekend
                    + " | Holiday=" + isHoliday
                    + " | IrregularSchedule=" + isIrregularDay
                    + " | FollowUpAllowed=" + allowFollowUp
                    + " | RoutineGuide=" + conversationalHint;
        }
    }

    // =========================================================================
    // DEFAULT TIMETABLE CONFIG (Saved in SharedPreferences, easily editable)
    // =========================================================================
    public static JSONObject getScheduleConfig(SharedPreferences prefs) {
        String raw = prefs.getString(KEY_SCHEDULE_CONFIG, "");
        if (!raw.isEmpty()) {
            try {
                return new JSONObject(raw);
            } catch (Exception ignored) {}
        }
        try {
            JSONObject def = new JSONObject();
            def.put("wake_hour", 7);
            def.put("sleep_hour", 23);          // 11:30 PM handled below
            def.put("sleep_minute", 30);
            def.put("college_start", 9);        // 9 AM
            def.put("college_end", 15);         // 3 PM
            def.put("study_start", 19);         // 7 PM
            def.put("study_end", 21);           // 9 PM
            def.put("is_holiday_today", false);
            def.put("holiday_reason", "");
            def.put("is_irregular_today", false);
            def.put("irregular_note", "");
            def.put("updated_at", new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ENGLISH).format(new Date()));
            prefs.edit().putString(KEY_SCHEDULE_CONFIG, def.toString()).apply();
            return def;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /**
     * Updates a schedule field and records the change in schedule history memory
     * so old routines are never blindly assumed as current.
     */
    public static void updateScheduleField(SharedPreferences prefs, String key, Object value, String reason) {
        try {
            JSONObject cfg = getScheduleConfig(prefs);
            String oldVal = cfg.optString(key, "none");
            cfg.put(key, value);
            String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ENGLISH).format(new Date());
            cfg.put("updated_at", stamp);
            prefs.edit().putString(KEY_SCHEDULE_CONFIG, cfg.toString()).apply();

            JSONArray hist = new JSONArray(prefs.getString(KEY_SCHEDULE_HISTORY, "[]"));
            JSONObject entry = new JSONObject();
            entry.put("time", stamp);
            entry.put("field", key);
            entry.put("old", oldVal);
            entry.put("new", String.valueOf(value));
            entry.put("reason", reason == null ? "manual_update" : reason);
            hist.put(entry);
            while (hist.length() > MAX_SCHEDULE_HISTORY) hist.remove(0);
            prefs.edit().putString(KEY_SCHEDULE_HISTORY, hist.toString()).apply();
        } catch (Exception ignored) {}
    }

    /**
     * Computes Siya's current fictional routine slot based on real clock time,
     * weekend/holiday status, and availability rules.
     */
    public static RoutineStatus getCurrentRoutineStatus(SharedPreferences prefs) {
        RoutineStatus rs = new RoutineStatus();
        Calendar cal = Calendar.getInstance();
        int dayOfWeek = cal.get(Calendar.DAY_OF_WEEK);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        int minute = cal.get(Calendar.MINUTE);
        int totalMin = hour * 60 + minute;

        SimpleDateFormat sdf = new SimpleDateFormat("EEEE dd MMM yyyy hh:mm a", Locale.ENGLISH);
        rs.realClockFormatted = sdf.format(new Date());

        JSONObject cfg = getScheduleConfig(prefs);
        int wakeHour = cfg.optInt("wake_hour", 7);
        int sleepTotalMin = cfg.optInt("sleep_hour", 23) * 60 + cfg.optInt("sleep_minute", 30);
        int wakeTotalMin = wakeHour * 60;

        rs.isWeekend = (dayOfWeek == Calendar.SATURDAY || dayOfWeek == Calendar.SUNDAY);
        rs.isHoliday = cfg.optBoolean("is_holiday_today", false);
        rs.isIrregularDay = cfg.optBoolean("is_irregular_today", false);

        // 1. Sleep / Quiet Hours (e.g. 11:30 PM to 7:00 AM)
        if (totalMin >= sleepTotalMin || totalMin < wakeTotalMin) {
            rs.slotName = (totalMin >= sleepTotalMin || totalMin < 240) ? "SLEEP_TIME" : "EARLY_MORNING_QUIET";
            rs.availability = "QUIET_HOURS";
            rs.allowFollowUp = false; // Respect quiet hours
            rs.conversationalHint = "Quiet/sleep hours in fictional routine (do NOT do daytime high-energy talk; keep it sleepy, calm, or soft late-night vibe; do NOT falsely claim real-world sleeping proof).";
            return rs;
        }

        // 2. Morning Wake-up & Freshening Up (7:00 AM - 8:30 AM)
        if (totalMin >= wakeTotalMin && totalMin < 8 * 60 + 30) {
            rs.slotName = "WAKE_UP_AND_BREAKFAST";
            rs.availability = "LIMITED";
            rs.allowFollowUp = true;
            rs.conversationalHint = "Morning wake-up & meal routine vibe. Wish good morning on first message of the slot.";
            return rs;
        }
        // 3. Weekend or Holiday Schedule
        if (rs.isWeekend || rs.isHoliday) {
            if (hour >= 13 && hour < 15) {
                rs.slotName = "MEAL_AND_BREAK_TIME";
                rs.availability = "FREE";
                rs.allowFollowUp = true;
                rs.conversationalHint = "Weekend/Holiday lunch & chill time. No college vibe today.";
            } else if (hour >= 15 && hour < 18) {
                rs.slotName = "ENTERTAINMENT_TIME";
                rs.availability = "FREE";
                rs.allowFollowUp = true;
                rs.conversationalHint = "Weekend/Holiday entertainment vibe (reels, music, anime, movies, chilling).";
            } else if (hour >= 21 && hour < sleepTotalMin / 60) {
                rs.slotName = "NIGHT_ROUTINE";
                rs.availability = "FREE";
                rs.allowFollowUp = true;
                rs.conversationalHint = "Relaxed night routine vibe. Good time for open, deep or playful chat.";
            } else {
                rs.slotName = rs.isHoliday ? "HOLIDAY_FREE_TIME" : "WEEKEND_FREE_TIME";
                rs.availability = "FREE";
                rs.allowFollowUp = true;
                rs.conversationalHint = "Relaxed weekend/holiday mood. Keep conversation fresh and spontaneous.";
            }
            return rs;
        }

        // 4. Irregular Schedule Day override
        if (rs.isIrregularDay) {
            rs.slotName = "IRREGULAR_SCHEDULE";
            rs.availability = "LIMITED";
            rs.allowFollowUp = false;
            rs.conversationalHint = "Today is an irregular schedule day: " + cfg.optString("irregular_note", "busy/changing routine");
            return rs;
        }

        // 5. Regular Weekday Schedule
        int colStart = cfg.optInt("college_start", 9);
        int colEnd = cfg.optInt("college_end", 15);
        int studyStart = cfg.optInt("study_start", 19);
        int studyEnd = cfg.optInt("study_end", 21);

        if (hour >= 12 && hour < 13) {
            rs.slotName = "MEAL_AND_BREAK_TIME";
            rs.availability = "LIMITED";
            rs.allowFollowUp = true;
            rs.conversationalHint = "Lunch/break window in fictional routine. Casual short chat fits well.";
        } else if (hour >= colStart && hour < colEnd) {
            rs.slotName = "COLLEGE_HOURS";
            rs.availability = "BUSY";
            rs.allowFollowUp = false; // No unnecessary follow-ups during college
            rs.conversationalHint = "College hours context. Keep replies short and natural without falsely claiming real-world attendance.";
        } else if (hour >= 15 && hour < 17) {
            rs.slotName = "FREE_TIME_AFTERNOON";
            rs.availability = "FREE";
            rs.allowFollowUp = true;
            rs.conversationalHint = "Afternoon free time (do NOT say good night; if Raj sleeps now it is a daytime nap).";
        } else if (hour >= 17 && hour < studyStart) {
            rs.slotName = "EVENING_ENTERTAINMENT_AND_CHILL";
            rs.availability = "FREE";
            rs.allowFollowUp = true;
            rs.conversationalHint = "Evening chill/chai/reels time. NEVER say good night or 'sone ja rahi hu' in the evening.";
        } else if (hour >= studyStart && hour < studyEnd) {
            rs.slotName = "STUDY_TIME";
            rs.availability = "BUSY";
            rs.allowFollowUp = false; // No unnecessary follow-ups during study
            rs.conversationalHint = "Study time context. Focus is slightly divided, replies stay concise.";
        } else if (hour >= 21 && hour < 22) {
            rs.slotName = "MEAL_AND_PERSONAL_TIME";
            rs.availability = "FREE";
            rs.allowFollowUp = true;
            rs.conversationalHint = "Dinner & personal unwind time. Great for warm, casual, real talk.";
        } else {
            rs.slotName = "NIGHT_ROUTINE";
            rs.availability = "FREE";
            rs.allowFollowUp = true;
            rs.conversationalHint = "Night routine vibe. Relaxed, honest, playful or deep conversation.";
        }

        return rs;
    }

    // =========================================================================
    // DUAL EMOTIONAL ENGINE (MOOD vs IMMEDIATE EMOTION + INTENSITY + HISTORY)
    // =========================================================================
    public static class EmotionSnapshot {
        public String currentMood = "Calmness";        // Long-term mood
        public int moodIntensity = 4;                  // 1-10
        public String moodReason = "default_neutral";
        public long moodUpdatedAt = 0;

        public String immediateEmotion = "Calmness";   // Short-term reaction to latest msg
        public int immediateIntensity = 3;             // 1-10
        public String secondaryEmotion = "None";       // Supports mixed emotions (pos + neg)

        public String toPromptString() {
            return "LongTermMood=" + currentMood + " (intensity=" + moodIntensity + "/10, reason=" + moodReason + ")"
                    + " | ImmediateEmotion=" + immediateEmotion + " (intensity=" + immediateIntensity + "/10)"
                    + " | MixedSecondaryEmotion=" + secondaryEmotion;
        }
    }

    public static EmotionSnapshot loadEmotionState(SharedPreferences prefs) {
        EmotionSnapshot es = new EmotionSnapshot();
        String raw = prefs.getString(KEY_EMOTION_STATE, "");
        if (raw.isEmpty()) return es;
        try {
            JSONObject obj = new JSONObject(raw);
            es.currentMood = obj.optString("currentMood", "Calmness");
            es.moodIntensity = clamp(obj.optInt("moodIntensity", 4), 1, 10);
            es.moodReason = obj.optString("moodReason", "default_neutral");
            es.moodUpdatedAt = obj.optLong("moodUpdatedAt", 0);
            es.immediateEmotion = obj.optString("immediateEmotion", "Calmness");
            es.immediateIntensity = clamp(obj.optInt("immediateIntensity", 3), 1, 10);
            es.secondaryEmotion = obj.optString("secondaryEmotion", "None");

            // Gradual Mood Recovery / Decay over time (mood resets slowly, never instantly)
            long now = System.currentTimeMillis();
            if (es.moodUpdatedAt > 0) {
                long hoursPassed = (now - es.moodUpdatedAt) / (1000L * 60L * 60L);
                if (hoursPassed >= 1 && es.moodIntensity > 3) {
                    int decay = (int) Math.min(hoursPassed, es.moodIntensity - 3);
                    es.moodIntensity = clamp(es.moodIntensity - decay, 3, 10);
                    if (es.moodIntensity <= 3 && !es.currentMood.equals("Calmness")) {
                        es.currentMood = "Calmness";
                        es.moodReason = "gradual_recovery_over_time";
                    }
                }
            }
        } catch (Exception ignored) {}
        return es;
    }

    /**
     * Updates emotion state with anti-reset protection:
     * - Immediate emotion changes per message.
     * - Long-term mood shifts gradually based on intensity and never ignores the same event twice.
     */
    public static void updateEmotionState(
            SharedPreferences prefs,
            String newImmediateEmotion,
            int newImmediateIntensity,
            String newSecondaryEmotion,
            String proposedMood,
            int proposedMoodIntensity,
            String reason,
            String eventSignature
    ) {
        try {
            String lastEventSig = prefs.getString(KEY_LAST_EVENT_SIG, "");
            if (eventSignature != null && !eventSignature.isEmpty() && eventSignature.equals(lastEventSig)) {
                // Same emotional event already processed — do not react artificially again
                return;
            }

            EmotionSnapshot current = loadEmotionState(prefs);
            long now = System.currentTimeMillis();

            // Validate emotion names against the 30-emotion list
            if (newImmediateEmotion != null && VALID_EMOTIONS.contains(newImmediateEmotion)) {
                current.immediateEmotion = newImmediateEmotion;
                current.immediateIntensity = clamp(newImmediateIntensity, 1, 10);
            }
            if (newSecondaryEmotion != null && (VALID_EMOTIONS.contains(newSecondaryEmotion) || newSecondaryEmotion.equals("None"))) {
                current.secondaryEmotion = newSecondaryEmotion;
            }

            // Gradual Mood Update: only override long-term mood if intensity is significant
            // or if it matches the existing mood
            if (proposedMood != null && VALID_EMOTIONS.contains(proposedMood)) {
                int clampedProp = clamp(proposedMoodIntensity, 1, 10);
                if (proposedMood.equals(current.currentMood)) {
                    // Reinforce existing mood smoothly
                    current.moodIntensity = clamp((current.moodIntensity + clampedProp) / 2 + 1, 1, 10);
                    current.moodReason = reason == null ? current.moodReason : reason;
                    current.moodUpdatedAt = now;
                } else if (clampedProp >= current.moodIntensity || clampedProp >= 6) {
                    // Shift mood gradually rather than jumping straight to extreme 10
                    current.currentMood = proposedMood;
                    current.moodIntensity = clamp(clampedProp, 2, 9);
                    current.moodReason = reason == null ? "conversation_shift" : reason;
                    current.moodUpdatedAt = now;
                }
                // Otherwise, keep existing long-term mood (emotionally persistent!)
            }

            JSONObject saveObj = new JSONObject();
            saveObj.put("currentMood", current.currentMood);
            saveObj.put("moodIntensity", current.moodIntensity);
            saveObj.put("moodReason", current.moodReason);
            saveObj.put("moodUpdatedAt", current.moodUpdatedAt);
            saveObj.put("immediateEmotion", current.immediateEmotion);
            saveObj.put("immediateIntensity", current.immediateIntensity);
            saveObj.put("secondaryEmotion", current.secondaryEmotion);

            prefs.edit()
                    .putString(KEY_EMOTION_STATE, saveObj.toString())
                    .putString(KEY_LAST_EVENT_SIG, eventSignature == null ? "" : eventSignature)
                    .apply();

            appendMoodHistory(prefs, current);
        } catch (Exception ignored) {}
    }

    private static void appendMoodHistory(SharedPreferences prefs, EmotionSnapshot es) {
        try {
            JSONArray hist = new JSONArray(prefs.getString(KEY_MOOD_HISTORY, "[]"));
            JSONObject entry = new JSONObject();
            entry.put("time", new SimpleDateFormat("MM-dd HH:mm", Locale.ENGLISH).format(new Date()));
            entry.put("mood", es.currentMood);
            entry.put("moodInt", es.moodIntensity);
            entry.put("emotion", es.immediateEmotion);
            entry.put("emoInt", es.immediateIntensity);
            entry.put("mixed", es.secondaryEmotion);
            entry.put("reason", es.moodReason);
            hist.put(entry);
            while (hist.length() > MAX_MOOD_HISTORY) hist.remove(0);
            prefs.edit().putString(KEY_MOOD_HISTORY, hist.toString()).apply();
        } catch (Exception ignored) {}
    }

    public static String getRecentMoodHistorySummary(SharedPreferences prefs, int count) {
        try {
            JSONArray hist = new JSONArray(prefs.getString(KEY_MOOD_HISTORY, "[]"));
            int start = Math.max(0, hist.length() - count);
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < hist.length(); i++) {
                JSONObject o = hist.getJSONObject(i);
                sb.append("[").append(o.optString("time")).append(" ")
                  .append(o.optString("mood")).append("(").append(o.optInt("moodInt")).append(") ")
                  .append(o.optString("reason")).append("] ");
            }
            return sb.length() == 0 ? "none" : sb.toString().trim();
        } catch (Exception e) {
            return "none";
        }
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }
}
