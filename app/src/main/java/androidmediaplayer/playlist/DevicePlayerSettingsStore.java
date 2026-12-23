package androidmediaplayer.playlist;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Device settings keyed to stable playlist entries, with its own immutable revision. */
public final class DevicePlayerSettingsStore {
    private final MediaPlaylistStore store;

    public DevicePlayerSettingsStore(MediaPlaylistStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    public Snapshot read() throws IOException { return store.readPlayerSettings(); }

    public Snapshot save(long expectedSettingsVersion, PlaylistPolicy.Mode repeatMode,
                         Map<String, String> customNext) throws IOException {
        return store.savePlayerSettings(expectedSettingsVersion, repeatMode, customNext);
    }

    public static final class Snapshot {
        public final long settingsVersion;
        public final PlaylistPolicy.Mode repeatMode;
        public final Map<String, String> customNext;

        Snapshot(long settingsVersion, PlaylistPolicy.Mode repeatMode, Map<String, String> customNext) {
            this.settingsVersion = settingsVersion;
            this.repeatMode = Objects.requireNonNull(repeatMode, "repeatMode");
            this.customNext = Collections.unmodifiableMap(new LinkedHashMap<>(customNext));
        }
    }
}
