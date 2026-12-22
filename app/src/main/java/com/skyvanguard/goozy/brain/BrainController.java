package com.skyvanguard.goozy.brain;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.skyvanguard.goozy.engine.GooseAI;
import com.skyvanguard.goozy.engine.GooseLLM;
import com.skyvanguard.goozy.engine.GooseSystemReactions;
import com.skyvanguard.goozy.engine.GooseTasks;
import com.skyvanguard.goozy.engine.TheGoose;
import com.skyvanguard.goozy.GooseEvolution;
import com.skyvanguard.goozy.PetAppearance;
import com.skyvanguard.goozy.PetNeeds;
import com.skyvanguard.goozy.PetPersonality;
import com.skyvanguard.goozy.brain.backend.TemplateBackend;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Connects the brain to the game: builds the state snapshot, decides when to
 * trigger each thought, and translates intents into goose actions.
 *
 * All methods are called from the main thread.
 */
public final class BrainController {
    private static final String TAG = "BrainController";
    private static final String MEMORY_FILE = "brain/memory.json";
    private static final String DIARY_DATE_FORMAT = "yyyy-MM-dd";

    private static final int MAX_RECENT_EVENTS = 8;
    /** Thinking is free with templates: keep the original game rhythm. */
    private static final long TEMPLATE_MIN_INTERVAL_MS = 6_000L;
    private static final float SLOW_CHECK_INTERVAL_SECONDS = 30f;
    private static final long NEED_ALERT_COOLDOWN_MS = 10 * 60_000L;
    private static final int DIARY_HOUR = 21;
    private static final float CRITICAL_HUNGER = 90f;
    private static final float CRITICAL_ENERGY = 10f;
    private static final float CRITICAL_HAPPINESS = 10f;
    private static final float CRITICAL_HYGIENE = 15f;

    /** For screens that want to observe what the goose replies (chat, test). */
    public interface ReplyListener {
        void onReply(BrainIntent intent, String backendId);

        void onError(LlmException error, String backendId);
    }

    private static Context appContext;
    private static BrainConfig config;
    private static BrainMemory memory;
    private static GooseBrain brain;
    private static GooseVoice voice;
    private static ReplyListener replyListener;
    private static final List<String> recentEvents = new ArrayList<>();
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    private static float slowCheckTimer = 0f;
    private static long lastNeedAlertMs = 0L;
    private static boolean wasSleeping = false;

    private BrainController() {
    }

    // ============== LIFECYCLE ==============

    public static void start(Context context) {
        ensureInitialized(context);
        rebuildBrain();
        slowCheckTimer = 0f;
        wasSleeping = false;
        lastAction = BrainAction.NONE;
        secondLastAction = BrainAction.NONE;
    }

    public static void stop() {
        if (brain != null) {
            brain.release();
            brain = null;
        }
        releaseVoice();
        recentEvents.clear();
    }

    /** Re-reads configuration; call after changing settings. */
    public static void reloadConfig(Context context) {
        ensureInitialized(context);
        if (brain == null) {
            ensureBrain(context);
            return;
        }
        brain.release();
        rebuildBrain();
    }

    private static void ensureInitialized(Context context) {
        if (appContext != null) return;
        appContext = context.getApplicationContext();
        config = new BrainConfig(appContext);
        memory = new BrainMemory(new File(appContext.getFilesDir(), MEMORY_FILE));
    }

    private static void releaseVoice() {
        if (voice != null) {
            voice.release();
            voice = null;
        }
    }

    private static void speakIfEnabled(String text, BrainTrigger trigger) {
        if (!config.isVoiceEnabled()) {
            releaseVoice();
            return;
        }
        if (voice == null) {
            voice = new GooseVoice(appContext, config.getLanguage());
        }
        voice.speak(text, trigger.kind.isUserInitiated());
    }

    private static void rebuildBrain() {
        // Language may have changed: voice will be recreated on next use
        releaseVoice();
        GooseLLM.setLanguage(config.getLanguage());
        LlmBackend primary = BackendCatalog.create(appContext, config);
        LlmBackend fallback = new TemplateBackend(BrainController::templatePhrase);

        brain = new GooseBrain(primary, fallback, new PromptBuilder(config.getLanguage()),
                memory, mainHandler::post, android.os.SystemClock::elapsedRealtime);
        brain.setMinIntervalMs(primary == null
                ? TEMPLATE_MIN_INTERVAL_MS : config.getIntervalSeconds() * 1000L);
        Log.i(TAG, "Brain: " + (primary != null ? primary.getId() : TemplateBackend.ID));
        brain.setListener(new GooseBrain.Listener() {
            @Override
            public void onIntent(BrainIntent intent, BrainTrigger trigger, String backendId) {
                applyIntent(intent, trigger, backendId);
            }

            @Override
            public void onBackendError(LlmException error, String backendId) {
                Log.w(TAG, "Backend " + backendId + " failed ("
                        + error.getKind() + "): " + error.getMessage());
                if (replyListener != null) {
                    replyListener.onError(error, backendId);
                }
            }
        });
    }

    /** Original game templates as fallback. */
    private static String templatePhrase(String tag) {
        final String[] result = new String[1];
        GooseLLM.ThoughtCallback capture = thought -> result[0] = thought;

        if (BrainTrigger.Kind.PETTED.name().equals(tag)) {
            GooseLLM.generateResponse("pet", capture);
        } else if (BrainTrigger.Kind.FED.name().equals(tag)) {
            GooseLLM.generateResponse("feed", capture);
        } else if (BrainTrigger.Kind.PLAYED.name().equals(tag)) {
            GooseLLM.generateResponse("play", capture);
        } else if (BrainTrigger.Kind.DRAGGED.name().equals(tag)) {
            GooseLLM.generateResponse("drag", capture);
        } else if (BrainTrigger.Kind.GREETING.name().equals(tag)) {
            GooseLLM.generateResponse("hello", capture);
        } else if (BrainTrigger.Kind.DIARY.name().equals(tag)
                || BrainTrigger.Kind.NOTE.name().equals(tag)) {
            // A diary entry or note made from a random phrase adds nothing:
            // skip diary and let notes use one of the built-in texts
            return null;
        } else {
            GooseLLM.generateThought(appContext, capture);
        }
        return result[0];
    }

    // ============== INPUTS ==============

    public static BrainMemory getMemory(Context context) {
        ensureInitialized(context);
        return memory;
    }

    public static void setReplyListener(ReplyListener listener) {
        replyListener = listener;
    }

    /**
     * The goose went to fetch a note: if thinking with a model, let it write it.
     * With templates, one of the built-in notes is used.
     */
    public static void requestNote() {
        if (brain == null || TemplateBackend.ID.equals(brain.getActiveBackendId())) return;
        requestThought(BrainTrigger.Kind.NOTE, "");
    }

    public static boolean isRunning() {
        return brain != null;
    }

    public static String getActiveBackendId() {
        return brain != null ? brain.getActiveBackendId() : TemplateBackend.ID;
    }

    /** Records something that happened so the goose keeps it in mind. */
    public static void recordEvent(String description) {
        if (description == null || description.trim().isEmpty()) return;
        recentEvents.add(description.trim());
        while (recentEvents.size() > MAX_RECENT_EVENTS) {
            recentEvents.remove(0);
        }
    }

    /**
     * Thought requested by the game. Only runs while the goose is on screen.
     *
     * @return true if the goose started thinking
     */
    public static boolean requestThought(BrainTrigger.Kind kind, String detail) {
        if (brain == null || !TheGoose.isRunning()) return false;
        recordTriggerAsEvent(kind);
        return brain.think(buildSnapshot(), new BrainTrigger(kind, detail));
    }

    /**
     * Thought requested from an app screen. Works even if the goose isn't on screen.
     *
     * @return true if the goose started thinking
     */
    public static boolean think(Context context, BrainTrigger.Kind kind, String detail) {
        ensureBrain(context);
        if (kind == BrainTrigger.Kind.CHAT) {
            recordEvent("your human wrote to you: " + detail);
        }
        return brain.think(buildSnapshot(), new BrainTrigger(kind, detail));
    }

    private static void ensureBrain(Context context) {
        ensureInitialized(context);
        if (brain != null) return;
        // Without the goose on screen, nobody has loaded pet state yet
        com.skyvanguard.goozy.PetRepository.ensureLoaded(appContext);
        GooseEvolution.init(appContext);
        GooseLLM.initialize(appContext);
        GooseSystemReactions.init(appContext);
        rebuildBrain();
    }

    private static void recordTriggerAsEvent(BrainTrigger.Kind kind) {
        switch (kind) {
            case PETTED:
                recordEvent("your human petted you");
                break;
            case FED:
                recordEvent("your human fed you");
                break;
            case PLAYED:
                recordEvent("you played with your human");
                break;
            case DRAGGED:
                recordEvent("your human dragged you across the screen");
                break;
            case CLEANED:
                recordEvent("your human bathed you");
                break;
            case HEALED:
                recordEvent("your human gave you medicine");
                break;
            default:
                break;
        }
    }

    /** Slow checks: critical needs, sleep, and diary. */
    public static void onTick(float deltaTime) {
        if (brain == null) return;
        slowCheckTimer += deltaTime;

        boolean isSleeping = GooseTasks.GooseTask.Sleeping.name()
                .equals(TheGoose.getCurrentTaskName());
        if (isSleeping && !wasSleeping) {
            requestThought(BrainTrigger.Kind.DREAM, "");
        }
        wasSleeping = isSleeping;

        if (slowCheckTimer < SLOW_CHECK_INTERVAL_SECONDS) return;
        slowCheckTimer = 0f;

        checkCriticalNeeds();
        checkDiary();
    }

    private static void checkCriticalNeeds() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastNeedAlertMs < NEED_ALERT_COOLDOWN_MS) return;

        PetNeeds needs = PetNeeds.get();
        String detail = null;
        if (needs.hunger > CRITICAL_HUNGER) {
            detail = "hunger";
        } else if (needs.energy < CRITICAL_ENERGY) {
            detail = "exhaustion";
        } else if (needs.happiness < CRITICAL_HAPPINESS) {
            detail = "sadness";
        } else if (needs.isSick()) {
            detail = "illness";
        } else if (needs.hygiene < CRITICAL_HYGIENE) {
            detail = "dirtiness";
        }
        if (detail != null && requestThought(BrainTrigger.Kind.NEED_CRITICAL, detail)) {
            lastNeedAlertMs = now;
        }
    }

    private static void checkDiary() {
        if (brain.getActiveBackendId().equals(TemplateBackend.ID)) return;
        if (Calendar.getInstance().get(Calendar.HOUR_OF_DAY) < DIARY_HOUR) return;
        if (memory.hasDiaryEntryFor(today())) return;
        requestThought(BrainTrigger.Kind.DIARY, "");
    }

    private static String today() {
        return new SimpleDateFormat(DIARY_DATE_FORMAT, Locale.ROOT).format(new Date());
    }

    // ============== STATE SNAPSHOT ==============

    static PetSnapshot buildSnapshot() {
        PetNeeds needs = PetNeeds.get();
        PetPersonality personality = PetPersonality.get();
        Calendar now = Calendar.getInstance();
        String dayName = now.getDisplayName(Calendar.DAY_OF_WEEK, Calendar.LONG,
                Locale.ENGLISH);

        return PetSnapshot.builder()
                .petName(PetAppearance.get().petName)
                .needs(needs.hunger, needs.energy, needs.happiness)
                .care(needs.hygiene, needs.health)
                .personality(personality.playfulness, personality.affection,
                        personality.bravery, personality.mischief)
                .stage(GooseEvolution.getCurrentStage().displayName,
                        GooseEvolution.getAgeMinutes())
                .currentActivity(describeTask(TheGoose.getCurrentTaskName()))
                .clock(now.get(Calendar.HOUR_OF_DAY), dayName)
                .battery(GooseSystemReactions.getBatteryLevel(),
                        GooseSystemReactions.isCharging())
                .recentEvents(recentEvents)
                .build();
    }

    private static String describeTask(String taskName) {
        if (taskName == null || taskName.isEmpty()) return "";
        switch (taskName) {
            case "Wander":
                return "wandering around";
            case "Sleeping":
                return "sleeping";
            case "Eating":
                return "eating";
            case "Playing":
                return "playing";
            case "Sad":
                return "sulking in a corner";
            case "Happy":
                return "celebrating";
            case "Seeking":
                return "looking for your human";
            case "MudDash":
                return "leaving muddy footprints";
            case "FetchNote":
                return "fetching a note for your human";
            case "BeingPetted":
                return "getting petted";
            case "BeingDragged":
                return "dangling in the air, grabbed by your human";
            default:
                return "getting into mischief";
        }
    }

    // ============== OUTPUTS ==============

    private static void applyIntent(BrainIntent intent, BrainTrigger trigger, String backendId) {
        Log.d(TAG, "[" + backendId + "] " + trigger.kind + " -> say=\"" + intent.say
                + "\" mood=" + intent.mood + " action=" + intent.action);
        if (replyListener != null) {
            replyListener.onReply(intent, backendId);
        }

        if (trigger.kind == BrainTrigger.Kind.NOTE) {
            if (intent.hasSpeech() && !TemplateBackend.ID.equals(backendId)) {
                com.skyvanguard.goozy.engine.GooseNotes.offerText(intent.say);
            }
            return;
        }

        if (trigger.kind == BrainTrigger.Kind.DIARY) {
            if (intent.hasSpeech()) {
                memory.writeDiary(today(), intent.say);
                TheGoose.setThought("*writes in diary*");
            }
            return;
        }

        if (intent.hasSpeech()) {
            speakIfEnabled(intent.say, trigger);
        }

        if (!TheGoose.isRunning()) return;

        if (intent.hasSpeech()) {
            TheGoose.setThought(intent.say);
            recordEvent("you said: " + intent.say);
        } else {
            TheGoose.showEmoji(emojiFor(intent.mood));
        }

        // Small models repeat the same action: skip a third time in a row
        BrainAction action = intent.action;
        boolean isThirdInARow = action != BrainAction.NONE
                && action == lastAction && action == secondLastAction;
        secondLastAction = lastAction;
        lastAction = action;
        if (!isThirdInARow) {
            performAction(action);
        }
    }

    private static BrainAction lastAction = BrainAction.NONE;
    private static BrainAction secondLastAction = BrainAction.NONE;

    private static String emojiFor(BrainMood mood) {
        switch (mood) {
            case HAPPY:
                return ":)";
            case EXCITED:
                return "!!!";
            case LOVING:
                return "<3";
            case SLEEPY:
                return "zzz";
            case HUNGRY:
                return "bread?";
            case SAD:
                return ":(";
            case ANGRY:
                return ">:(";
            case MISCHIEVOUS:
                return ">:)";
            case CURIOUS:
                return "?";
            case SCARED:
                return "!!";
            case NEUTRAL:
            default:
                return "";
        }
    }

    private static void performAction(BrainAction action) {
        switch (action) {
            case WANDER:
                TheGoose.requestTask(GooseTasks.GooseTask.Wander);
                break;
            case NAP:
                TheGoose.requestTask(GooseTasks.GooseTask.Sleeping);
                break;
            case TRACK_MUD:
                TheGoose.requestTask(GooseTasks.GooseTask.MudDash);
                break;
            case SEEK_ATTENTION:
                TheGoose.requestTask(GooseTasks.GooseTask.Seeking);
                break;
            case SULK:
                TheGoose.requestTask(GooseTasks.GooseTask.Sad);
                break;
            case CELEBRATE:
                TheGoose.requestTask(GooseTasks.GooseTask.Happy);
                break;
            case ZOOMIES:
                TheGoose.requestEvent(GooseAI.RandomEvent.ZOOMIES);
                break;
            case DANCE:
                TheGoose.requestEvent(GooseAI.RandomEvent.DANCE);
                break;
            case SPIN:
                TheGoose.requestEvent(GooseAI.RandomEvent.SPIN);
                break;
            case SING:
                TheGoose.requestEvent(GooseAI.RandomEvent.SINGING);
                break;
            case HONK:
                TheGoose.requestEvent(GooseAI.RandomEvent.RANDOM_HONK);
                break;
            case STRETCH:
                TheGoose.requestEvent(GooseAI.RandomEvent.STRETCH);
                break;
            case LOOK_AROUND:
                TheGoose.requestEvent(GooseAI.RandomEvent.LOOK_AROUND);
                break;
            case PLAY_DEAD:
                TheGoose.requestEvent(GooseAI.RandomEvent.PLAY_DEAD);
                break;
            case MOONWALK:
                TheGoose.requestEvent(GooseAI.RandomEvent.MOONWALK);
                break;
            case NONE:
            default:
                break;
        }
    }
}
