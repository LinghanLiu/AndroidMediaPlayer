package androidmediaplayer.playlist;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Device settings keyed to stable playlist entries, with its own immutable revision. */
public final class DevicePlayerSettingsStore {
    public static final int DEFAULT_IMAGE_DURATION_MS = 5000;
    public static final int MIN_IMAGE_DURATION_MS = 250;
    public static final int MAX_IMAGE_DURATION_MS = 600000;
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
        return store.savePlayerSettings(expectedSettingsVersion, repeatMode, customNext, imageDurationMs);
    }

    public static final class Snapshot {
        public final long settingsVersion;
        public final PlaylistPolicy.Mode repeatMode;
        public final Map<String, String> customNext;
        public final int imageDurationMs;

        Snapshot(long settingsVersion, PlaylistPolicy.Mode repeatMode, Map<String, String> customNext, int imageDurationMs) {
            if (imageDurationMs < MIN_IMAGE_DURATION_MS || imageDurationMs > MAX_IMAGE_DURATION_MS) {
                throw new IllegalArgumentException("imageDurationMs outside supported range");
            }
            this.imageDurationMs = imageDurationMs;
            this.settingsVersion = settingsVersion;
            this.repeatMode = Objects.requireNonNull(repeatMode, "repeatMode");
            this.customNext = Collections.unmodifiableMap(new LinkedHashMap<>(customNext));
        }
    }
}
