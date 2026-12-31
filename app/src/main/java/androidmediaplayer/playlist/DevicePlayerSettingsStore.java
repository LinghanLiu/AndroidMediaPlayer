package androidmediaplayer.playlist;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Device settings keyed to stable playlist entries, with its own immutable revision. */
public final class DevicePlayerSettingsStore {
    public static final int DEFAULT_IMAGE_DURATION_MS = 5000;
    public static final int DEFAULT_WELCOME_DURATION_MS = -1;
    public static final int DEFAULT_NDI_DURATION_MS = -1;
    public static final int DEFAULT_TRANSITION_DURATION_MS = 0;
    public static final boolean DEFAULT_AUTO_PLAY = true;

    public static boolean validTransitionDuration(long ms) {return ms==0 || ms==400 || ms==1000;}
    public static final int MIN_IMAGE_DURATION_MS = 250;
    public static final int MAX_IMAGE_DURATION_MS = 600000;
    public static boolean validOptionalDuration(long ms) {
        return ms == -1 || (ms >= MIN_IMAGE_DURATION_MS && ms <= MAX_IMAGE_DURATION_MS);
    }
    public enum DisplayMode { SOURCE, WINDOW }
    public static final DisplayMode DEFAULT_DISPLAY_MODE = DisplayMode.WINDOW;
    private final MediaPlaylistStore store;

    public DevicePlayerSettingsStore(MediaPlaylistStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    public Snapshot read() throws IOException { return store.readPlayerSettings(); }

    public Snapshot save(long expectedSettingsVersion, PlaylistPolicy.Mode repeatMode,
                         Map<String, String> customNext) throws IOException {
        return save(expectedSettingsVersion, repeatMode, customNext, null);
    }

    public Snapshot save(long expectedSettingsVersion, PlaylistPolicy.Mode repeatMode,
                         Map<String, String> customNext, Integer imageDurationMs) throws IOException {
        return save(expectedSettingsVersion, repeatMode, customNext, imageDurationMs, null);
    }

    public Snapshot save(long expectedSettingsVersion, PlaylistPolicy.Mode repeatMode,
                         Map<String, String> customNext, Integer imageDurationMs,
                         DisplayMode displayMode) throws IOException {
        return save(expectedSettingsVersion, repeatMode, customNext, imageDurationMs, displayMode, null);
    }

    public Snapshot save(long expectedSettingsVersion, PlaylistPolicy.Mode repeatMode,
                         Map<String, String> customNext, Integer imageDurationMs,
                         DisplayMode displayMode,Integer transitionDurationMs) throws IOException {
        return save(expectedSettingsVersion,repeatMode,customNext,imageDurationMs,displayMode,transitionDurationMs,null);
    }

    public Snapshot save(long expectedSettingsVersion, PlaylistPolicy.Mode repeatMode,
                         Map<String, String> customNext, Integer imageDurationMs,
                         DisplayMode displayMode,Integer transitionDurationMs,Boolean autoPlay) throws IOException {
        return save(expectedSettingsVersion,repeatMode,customNext,imageDurationMs,displayMode,transitionDurationMs,autoPlay,null,null);
    }

    public Snapshot save(long expectedSettingsVersion, PlaylistPolicy.Mode repeatMode,
                         Map<String, String> customNext, Integer imageDurationMs,
                         DisplayMode displayMode,Integer transitionDurationMs,Boolean autoPlay,
                         Integer welcomeDurationMs, Integer ndiDurationMs) throws IOException {
        return store.savePlayerSettings(expectedSettingsVersion,repeatMode,customNext,imageDurationMs,displayMode,transitionDurationMs,autoPlay,welcomeDurationMs,ndiDurationMs);
    }

    public static String displayModeName(DisplayMode displayMode) {
        switch (Objects.requireNonNull(displayMode, "displayMode")) {
            case SOURCE: return "source";
            case WINDOW: return "window";
            default: throw new AssertionError(displayMode);
        }
    }

    public static DisplayMode parseDisplayMode(String name) {
        if ("source".equals(name)) return DisplayMode.SOURCE;
        if ("window".equals(name)) return DisplayMode.WINDOW;
        throw new IllegalArgumentException("Invalid display mode");
    }

    public static final class Snapshot {
        public final long settingsVersion;
        public final PlaylistPolicy.Mode repeatMode;
        public final Map<String, String> customNext;
        public final int imageDurationMs;
        public final int welcomeDurationMs;
        public final int ndiDurationMs;
        public final DisplayMode displayMode;
        public final int transitionDurationMs;
        public final boolean autoPlay;

        Snapshot(long settingsVersion, PlaylistPolicy.Mode repeatMode, Map<String, String> customNext,
                 int imageDurationMs, DisplayMode displayMode) {
            this(settingsVersion,repeatMode,customNext,imageDurationMs,displayMode,DEFAULT_TRANSITION_DURATION_MS,DEFAULT_AUTO_PLAY,DEFAULT_WELCOME_DURATION_MS,DEFAULT_NDI_DURATION_MS);
        }

        Snapshot(long settingsVersion, PlaylistPolicy.Mode repeatMode, Map<String,String> customNext,
                 int imageDurationMs, DisplayMode displayMode,int transitionDurationMs) {
            this(settingsVersion,repeatMode,customNext,imageDurationMs,displayMode,transitionDurationMs,DEFAULT_AUTO_PLAY,DEFAULT_WELCOME_DURATION_MS,DEFAULT_NDI_DURATION_MS);
        }

        Snapshot(long settingsVersion, PlaylistPolicy.Mode repeatMode, Map<String,String> customNext,
                 int imageDurationMs, DisplayMode displayMode,int transitionDurationMs,boolean autoPlay) {
            this(settingsVersion,repeatMode,customNext,imageDurationMs,displayMode,transitionDurationMs,autoPlay,DEFAULT_WELCOME_DURATION_MS,DEFAULT_NDI_DURATION_MS);
        }

        Snapshot(long settingsVersion, PlaylistPolicy.Mode repeatMode, Map<String,String> customNext,
                 int imageDurationMs, DisplayMode displayMode,int transitionDurationMs,boolean autoPlay,
                 int welcomeDurationMs, int ndiDurationMs) {
            if(!validTransitionDuration(transitionDurationMs)) throw new IllegalArgumentException("Invalid transition duration");
            this.transitionDurationMs=transitionDurationMs;
            this.autoPlay=autoPlay;
            if (imageDurationMs < MIN_IMAGE_DURATION_MS || imageDurationMs > MAX_IMAGE_DURATION_MS) {
                throw new IllegalArgumentException("imageDurationMs outside supported range");
            }
            if (!validOptionalDuration(welcomeDurationMs)) {
                throw new IllegalArgumentException("welcomeDurationMs outside supported range");
            }
            if (!validOptionalDuration(ndiDurationMs)) {
                throw new IllegalArgumentException("ndiDurationMs outside supported range");
            }
            this.imageDurationMs = imageDurationMs;
            this.welcomeDurationMs = welcomeDurationMs;
            this.ndiDurationMs = ndiDurationMs;
            this.displayMode = Objects.requireNonNull(displayMode, "displayMode");
            this.settingsVersion = settingsVersion;
            this.repeatMode = Objects.requireNonNull(repeatMode, "repeatMode");
            this.customNext = Collections.unmodifiableMap(new LinkedHashMap<>(customNext));
        }
    }
}
