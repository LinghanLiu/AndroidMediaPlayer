package androidmediaplayer.playlist;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Objects;

/** Engine-independent V1 playlist selection. No playback or persistence side effects. */
public final class PlaylistPolicy {
    private PlaylistPolicy() {}

    public enum Media { VIDEO, AUDIO, STILL_IMAGE, NDI_STREAM, WELCOME_BANNER }
    public enum Mode { LIST, SINGLE, RETURN_FIRST, CUSTOM, ON_DEMAND }
    public enum Action { START, REPEAT_CONTINUOUS, HOLD, NONE, STOP }
    public enum Reason {
        LIST_SUCCESSOR, SINGLE, RETURN_FIRST, CUSTOM_JUMP, CUSTOM_SUCCESSOR,
        MANUAL_JUMP, MANUAL_NEXT, HISTORY, MANUAL_PREDECESSOR,
        EMPTY, STALE_CURRENT, INVALID_TARGET, ON_DEMAND
    }

    public static final class Entry {
        public final String id;
        public final Media media;

        public Entry(String id, Media media) {
            if (id == null || id.trim().isEmpty()) throw new IllegalArgumentException("Blank entry ID");
            this.id = id; // Do not normalize stable IDs.
            this.media = Objects.requireNonNull(media, "media");
        }
    }

    public static final class Config {
        public final List<Entry> entries;
        public final Mode mode;
        public final Map<String, String> customNext;
        private final Map<String, Integer> positions;

        public Config(List<Entry> entries, Mode mode, Map<String, String> customNext) {
            this.mode = Objects.requireNonNull(mode, "mode");
            List<Entry> snapshot = new ArrayList<>(Objects.requireNonNull(entries, "entries"));
            Map<String, Integer> index = new LinkedHashMap<>();
            for (int i = 0; i < snapshot.size(); i++) {
                String id = Objects.requireNonNull(snapshot.get(i), "entry").id;
                if (index.put(id, i) != null) throw new IllegalArgumentException("Duplicate entry ID: " + id);
            }
            Map<String, String> jumps = new LinkedHashMap<>(Objects.requireNonNull(customNext, "customNext"));
            for (Map.Entry<String, String> jump : jumps.entrySet()) {
                if (!index.containsKey(jump.getKey()) || !index.containsKey(jump.getValue())) {
                    throw new IllegalArgumentException("Unknown custom jump source or target: " + jump);
                }
            }
            this.entries = Collections.unmodifiableList(snapshot);
            this.customNext = Collections.unmodifiableMap(jumps);
            this.positions = Collections.unmodifiableMap(index);
        }
    }

    public static final class Transition {
        public final Action action;
        /** Null for NONE and STOP. A STOP never changes the selected item. */
        public final String targetId;
        public final Reason reason;
        /** For HISTORY: truncate the supplied history from this index (inclusive) after success. */
        public final int consumeHistoryFrom;

        private Transition(Action action, String targetId, Reason reason, int consumeHistoryFrom) {
            this.action = action;
            this.targetId = targetId;
            this.reason = reason;
            this.consumeHistoryFrom = consumeHistoryFrom;
        }
    }

    /**
     * Natural audio/video EOF or the timer ending for a still image. Unknown current IDs no-op
     * rather than implicitly launching unrelated media from a late callback.
     */
    public static Transition naturalEnd(Config config, String currentId) {
        Objects.requireNonNull(config, "config");
        if (config.entries.isEmpty()) return none(Reason.EMPTY);
        Integer current = config.positions.get(currentId);
        if (current == null) return none(Reason.STALE_CURRENT);
        switch (config.mode) {
            case LIST:
                return successor(config, current, Reason.LIST_SUCCESSOR);
            case SINGLE:
                return repeat(config.entries.get(current), Reason.SINGLE);
            case RETURN_FIRST:
                Entry first = config.entries.get(0);
                return current == 0 ? repeat(first, Reason.RETURN_FIRST) : start(first.id, Reason.RETURN_FIRST);
            case CUSTOM:
                String target = config.customNext.get(currentId);
                if (target == null) {
                    return new Transition(Action.STOP, null, Reason.CUSTOM_SUCCESSOR, -1);
                }
                if (target.equals(currentId)) {
                    return repeat(config.entries.get(current), Reason.CUSTOM_JUMP);
                }
                return start(target, Reason.CUSTOM_JUMP);
            case ON_DEMAND:
                // Explicit playback ended naturally. Stop without selecting any other item.
                return new Transition(Action.STOP, null, Reason.ON_DEMAND, -1);
            default:
                throw new AssertionError(config.mode);
        }
    }

    /** A valid explicit jump can establish the first current item; no current ID is needed. */
    public static Transition jump(Config config, String targetId) {
        Objects.requireNonNull(config, "config");
        if (config.entries.isEmpty()) return none(Reason.EMPTY);
        return config.positions.containsKey(targetId)
            ? start(targetId, Reason.MANUAL_JUMP) : none(Reason.INVALID_TARGET);
    }

    /** Manual next follows list order regardless of the natural-end mode. */
    public static Transition next(Config config, String currentId) {
        Objects.requireNonNull(config, "config");
        if (config.entries.isEmpty()) return none(Reason.EMPTY);
        Integer current = config.positions.get(currentId);
        return current == null ? none(Reason.STALE_CURRENT) : successor(config, current, Reason.MANUAL_NEXT);
    }

    /**
     * History is oldest to newest and contains entries visited before the current item.
     * Removed entries and repeated occurrences of the current item are skipped.
     * If there is no valid earlier visit, use the list predecessor (wrapping at the start).
     */
    public static Transition previous(Config config, String currentId, List<String> history) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(history, "history");
        if (config.entries.isEmpty()) return none(Reason.EMPTY);
        for (ListIterator<String> it = history.listIterator(history.size()); it.hasPrevious();) {
            String prior = it.previous();
            if (config.positions.containsKey(prior) && !prior.equals(currentId)) {
                return new Transition(Action.START, prior, Reason.HISTORY, it.nextIndex());
            }
        }
        Integer current = config.positions.get(currentId);
        if (current == null) return none(Reason.STALE_CURRENT);
        int prior = current == 0 ? config.entries.size() - 1 : current - 1;
        return start(config.entries.get(prior).id, Reason.MANUAL_PREDECESSOR);
    }

    private static Transition successor(Config config, int current, Reason reason) {
        int next = (current + 1) % config.entries.size();
        return start(config.entries.get(next).id, reason);
    }

    private static Transition repeat(Entry entry, Reason reason) {
        Action action = (entry.media == Media.STILL_IMAGE || entry.media == Media.WELCOME_BANNER)
            ? Action.HOLD : Action.REPEAT_CONTINUOUS;
        return new Transition(action, entry.id, reason, -1);
    }

    private static Transition start(String targetId, Reason reason) {
        return new Transition(Action.START, targetId, reason, -1);
    }

    private static Transition none(Reason reason) {
        return new Transition(Action.NONE, null, reason, -1);
    }
}
