package androidmediaplayer.playlist;

import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Private, single-process repository. Call synchronous operations off the UI thread.
 * Each store root must be app-owned and must not be writable by other processes.
 */
public final class MediaPlaylistStore {
    private static final Object LOCK = new Object();
    private static final Object UPLOAD_LOCK = new Object();
    private static final String MEDIA_PREFIX = "m-";
    private static final String LIST_PREFIX = "v-";
    private static final String STAGE_PREFIX = ".stage-";
    private static final int MEDIA_MAGIC = 0x414d4d31;
    private static final int VERIFIED_MEDIA_MAGIC = 0x414d4d32;
    private static final int LEGACY_LIST_MAGIC = 0x414d4c31;
    private static final int LIST_MAGIC = 0x414d4c32;
    private static final int LEGACY_SETTINGS_MAGIC = 0x414d5331;
    private static final int DURATION_SETTINGS_MAGIC = 0x414d5332;
    private static final int DISPLAY_SETTINGS_MAGIC = 0x414d5333;
    private static final int TRANSITION_SETTINGS_MAGIC = 0x414d5334;
    private static final int AUTOPLAY_SETTINGS_MAGIC = 0x414d5335;
    private static final int SETTINGS_MAGIC = 0x414d5336;
    private static final String TRASH_PREFIX = ".trash-";
    private static final Map<File, Integer> ACTIVE = new HashMap<>();
    private static final int LEGACY_HEAD_MAGIC = 0x414d4831;
    private static final int HEAD_MAGIC = 0x414d4832;
    private static final int MAX_RECORD = 8 * 1024 * 1024;
    private static final int MAX_ITEMS = 4096;
    private final File mediaDir;
    private final File playlistDir;
    private final File settingsDir;
    private final long maxUploadBytes;
    private final long quotaBytes;

    public static final class MediaRecord {
        public final String mediaId;
        public final String displayName;
        public final PlaylistPolicy.Media media;
        public final long sizeBytes;
        /** Bytes received for this import only; existing records use their persisted size. */
        public final transient long receivedBytes;
        public final String sha256;
        /** Non-null only for a still image validated by the configured trusted decoder. */
        public final ImagePayload.Format stillFormat;
        public final int width, height;
        public final long modifiedAtMs;

        private MediaRecord(String mediaId, String displayName, PlaylistPolicy.Media media, long sizeBytes, String sha256,
                            ImagePayload.Format stillFormat, int width, int height) {
            this(mediaId,displayName,media,sizeBytes,sha256,stillFormat,width,height,sizeBytes,0L);
        }

        private MediaRecord(String mediaId, String displayName, PlaylistPolicy.Media media, long sizeBytes, String sha256,
                            ImagePayload.Format stillFormat, int width, int height,long receivedBytes) {
            this(mediaId,displayName,media,sizeBytes,sha256,stillFormat,width,height,receivedBytes,System.currentTimeMillis());
        }

        private MediaRecord(String mediaId, String displayName, PlaylistPolicy.Media media, long sizeBytes, String sha256,
                            ImagePayload.Format stillFormat, int width, int height,long receivedBytes,long modifiedAtMs) {
            this.mediaId = mediaId;
            this.receivedBytes = receivedBytes;
            this.displayName = displayName;
            this.media = media;
            this.sizeBytes = sizeBytes;
            this.sha256 = sha256;
            this.stillFormat = stillFormat;
            this.width = width;
            this.height = height;
            this.modifiedAtMs = modifiedAtMs;
        }
    }

    public static final class Item {
        public final String entryId;
        public final String mediaId;

        public Item(String entryId, String mediaId) {
            if (entryId == null || entryId.trim().isEmpty() || entryId.length() > 256) {
                throw new IllegalArgumentException("Invalid entry ID");
            }
            requireMediaId(mediaId);
            this.entryId = entryId;
            this.mediaId = mediaId;
        }
    }

    public static final class Snapshot {
        public final long playlistVersion;
        public final List<Item> items;
        private Snapshot(long version, List<Item> items) {
            this.playlistVersion = version;
            this.items = Collections.unmodifiableList(new ArrayList<>(items));
        }
    }

    public static final class PlaybackSnapshot {
        public final Snapshot playlist;
        public final DevicePlayerSettingsStore.Snapshot settings;
        public final PlaylistPolicy.Config policy;

        private PlaybackSnapshot(Snapshot playlist, DevicePlayerSettingsStore.Snapshot settings,
                                 PlaylistPolicy.Config policy) {
            this.playlist = playlist;
            this.settings = settings;
            this.policy = policy;
        }
    }

    public static final class Storage {
        public final long availableBytes, totalBytes, mediaUsedBytes, mediaQuotaBytes;
        private Storage(long available, long total, long used, long quota) {
            availableBytes = available;
            totalBytes = total;
            mediaUsedBytes = used;
            mediaQuotaBytes = quota;
        }
    }

    public static final class MediaHold implements AutoCloseable {
        public final File file;
        private boolean closed;
        private ImagePayload.Format format;
        private MediaHold(File file) { this.file = file; }
        /** Non-null after successful holdImage(). The internal filename is never an extension hint. */
        public ImagePayload.Format stillFormat() { return format; }
        @Override public void close() {
            synchronized (LOCK) {
                if (closed) return;
                closed = true;
                int count = ACTIVE.get(file);
                if (count == 1) ACTIVE.remove(file); else ACTIVE.put(file, count - 1);
            }
        }
    }

    public static final class MediaInUseException extends IOException {
        private static final long serialVersionUID = 1L;
        public final boolean active;
        private MediaInUseException(boolean active) {
            super(active ? "Media has an active playback hold" : "Media referenced by current playlist");
            this.active = active;
        }
    }

    public static final class MediaNotFoundException extends FileNotFoundException {
        private static final long serialVersionUID = 1L;
        private MediaNotFoundException() { super("Managed media not found"); }
    }

    public static final class CustomReferenceConflictException extends IOException {
        private static final long serialVersionUID = 1L;
        private CustomReferenceConflictException(Throwable cause) { super("Current custom rule refers to removed entry", cause); }
    }

    public static final class VersionConflictException extends IOException {
        private static final long serialVersionUID = 1L;
        public final long actualVersion;
        private VersionConflictException(long actualVersion) {
            super("Playlist version conflict; current version is " + actualVersion);
            this.actualVersion = actualVersion;
        }
    }

    public static final class StoreUnavailableException extends IOException {
        private static final long serialVersionUID = 1L;
        private StoreUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static final class UploadException extends IOException {
        private static final long serialVersionUID = 1L;
        public enum Reason { TOO_LARGE, QUOTA, LENGTH_MISMATCH, EMPTY, INVALID_IMAGE, IMAGE_DIMENSIONS_EXCEEDED }
        public final Reason reason;
        private UploadException(Reason reason) {
            super(reason.name());
            this.reason = reason;
        }
        private UploadException(Reason reason, Throwable detail) {
            super(reason.name(), detail);
            this.reason = reason;
        }
    }

    public MediaPlaylistStore(File root, long maxUploadBytes, long quotaBytes) throws IOException {
        if (maxUploadBytes <= 0 || quotaBytes <= 0) throw new IllegalArgumentException("Invalid limits");
        this.maxUploadBytes = maxUploadBytes;
        this.quotaBytes = quotaBytes;
        File base = Objects.requireNonNull(root, "root").getCanonicalFile();
        mediaDir = new File(base, "media");
        playlistDir = new File(base, "playlists");
        settingsDir = new File(base, "player-settings");
        synchronized (UPLOAD_LOCK) {
            synchronized (LOCK) {
                ensureDir(mediaDir);
                ensureDir(playlistDir);
                ensureDir(settingsDir);
                ensureManagedDir(mediaDir);
                ensureManagedDir(playlistDir);
                ensureManagedDir(settingsDir);
                cleanupStages(mediaDir);
                cleanupStages(playlistDir);
                cleanupStages(settingsDir);
                cleanupTrash();
                initialize();
            }
        }
    }

    /** expectedSize: exact number of media bytes, or -1 if unknown. Caller owns the input stream. */
    public MediaRecord importMedia(InputStream input, long expectedSize, String displayName,
                                   PlaylistPolicy.Media media) throws IOException {
        if (media == PlaylistPolicy.Media.STILL_IMAGE) {
            throw new UploadException(UploadException.Reason.INVALID_IMAGE);
        }
        return importInternal(input, expectedSize, displayName, media, null);
    }

    /** Validation must use a trusted decoder configured by the application, not an HTTP client. */
    public MediaRecord importImage(InputStream input, long expectedSize, String displayName,
                                   ImagePayload.Validator decoder) throws IOException {
        return importInternal(input, expectedSize, displayName, PlaylistPolicy.Media.STILL_IMAGE,
                              Objects.requireNonNull(decoder, "decoder"));
    }

    /** Create or reuse a library entry representing a live NDI source so it can join playlists. */
    public MediaRecord importNdi(String displayName, String ndiName, String host, int port) throws IOException {
        requireDisplayName(displayName);
        String cleanNdi = ndiName == null ? "" : ndiName.trim();
        String cleanHost = host == null ? "" : host.trim();
        int cleanPort = (port > 0 && port <= 65535) ? port : 0;
        if (cleanNdi.isEmpty() && cleanHost.isEmpty()) {
            throw new IllegalArgumentException("NDI source name or host is required");
        }
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"ndiName\":\"");
        appendJsonEscaped(sb, cleanNdi);
        sb.append("\",\"host\":\"");
        appendJsonEscaped(sb, cleanHost);
        sb.append("\",\"port\":").append(cleanPort).append('}');
        byte[] payload = sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String targetHash = hex(digest().digest(payload));
        synchronized (UPLOAD_LOCK) {
            synchronized (LOCK) {
                for (MediaRecord existing : media()) {
                    if (existing.media == PlaylistPolicy.Media.NDI_STREAM && targetHash.equals(existing.sha256)) {
                        return existing;
                    }
                }
            }
            return importInternal(new ByteArrayInputStream(payload), payload.length,
                                  displayName, PlaylistPolicy.Media.NDI_STREAM, null);
        }
    }

    private static void appendJsonEscaped(StringBuilder sb, String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') { sb.append('\\').append(c); }
            else if (c >= 0x20) { sb.append(c); }
        }
    }

    public static final class NdiData {
        public final String mediaId;
        public final String displayName;
        public final String configJson;
        private NdiData(String mediaId, String displayName, String configJson) {
            this.mediaId = mediaId;
            this.displayName = displayName;
            this.configJson = configJson;
        }
    }

    /** Read an existing NDI source library entry for editing. */
    public NdiData readNdi(String mediaId) throws IOException {
        requireMediaId(mediaId);
        synchronized (LOCK) {
            MediaRecord rec = readMedia(mediaId);
            if (rec.media != PlaylistPolicy.Media.NDI_STREAM) {
                throw new IllegalArgumentException("Media is not an NDI source");
            }
            File payloadFile = new File(directoryFor(mediaId), "payload");
            String json = new String(java.nio.file.Files.readAllBytes(payloadFile.toPath()),
                                     java.nio.charset.StandardCharsets.UTF_8);
            return new NdiData(rec.mediaId, rec.displayName, json);
        }
    }

    /** Update an existing NDI source library entry in-place without changing its mediaId or playlist links. */
    public MediaRecord updateNdi(String mediaId, String displayName, String ndiName, String host, int port) throws IOException {
        requireMediaId(mediaId);
        requireDisplayName(displayName);
        String cleanNdi = ndiName == null ? "" : ndiName.trim();
        String cleanHost = host == null ? "" : host.trim();
        int cleanPort = (port > 0 && port <= 65535) ? port : 0;
        if (cleanNdi.isEmpty() && cleanHost.isEmpty()) {
            throw new IllegalArgumentException("NDI source name or host is required");
        }
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"ndiName\":\"");
        appendJsonEscaped(sb, cleanNdi);
        sb.append("\",\"host\":\"");
        appendJsonEscaped(sb, cleanHost);
        sb.append("\",\"port\":").append(cleanPort).append('}');
        byte[] payload = sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String sha = hex(digest().digest(payload));
        synchronized (UPLOAD_LOCK) {
            synchronized (LOCK) {
                MediaRecord existing = readMedia(mediaId);
                if (existing.media != PlaylistPolicy.Media.NDI_STREAM) {
                    throw new IllegalArgumentException("Media is not an NDI source");
                }
                File dir = directoryFor(mediaId);
                File payloadTmp = new File(dir, "payload.tmp");
                File recordTmp = new File(dir, "record.tmp");
                File payloadFile = new File(dir, "payload");
                File recordFile = new File(dir, "record");
                long now = System.currentTimeMillis();
                MediaRecord updated = new MediaRecord(mediaId, displayName, PlaylistPolicy.Media.NDI_STREAM,
                                                      payload.length, sha, null, 0, 0, payload.length, now);
                try {
                    try (FileOutputStream fos = new FileOutputStream(payloadTmp)) {
                        fos.write(payload);
                        fos.flush();
                        fos.getFD().sync();
                    }
                    writeFrame(recordTmp, encodeMedia(updated));
                    java.nio.file.Files.move(payloadTmp.toPath(), payloadFile.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    java.nio.file.Files.move(recordTmp.toPath(), recordFile.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    return readMedia(mediaId);
                } catch (IOException | RuntimeException e) {
                    delete(payloadTmp);
                    delete(recordTmp);
                    throw e;
                }
            }
        }
    }

    public static final class WelcomeData {
        public final String mediaId;
        public final String displayName;
        public final String configJson;
        private WelcomeData(String mediaId, String displayName, String configJson) {
            this.mediaId = mediaId;
            this.displayName = displayName;
            this.configJson = configJson;
        }
    }

    /** Create a new editable welcome banner program in the media library. */
    public MediaRecord importWelcome(String displayName, String configJson) throws IOException {
        requireDisplayName(displayName);
        if (configJson == null || configJson.trim().isEmpty()) {
            throw new IllegalArgumentException("Welcome configuration is required");
        }
        byte[] payload = configJson.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (payload.length > 256 * 1024) throw new IllegalArgumentException("Welcome configuration is too large");
        return importInternal(new ByteArrayInputStream(payload), payload.length,
                              displayName, PlaylistPolicy.Media.WELCOME_BANNER, null);
    }

    /** Update an existing welcome banner program in-place without changing its mediaId or playlist links. */
    public MediaRecord updateWelcome(String mediaId, String displayName, String configJson) throws IOException {
        requireMediaId(mediaId);
        requireDisplayName(displayName);
        if (configJson == null || configJson.trim().isEmpty()) {
            throw new IllegalArgumentException("Welcome configuration is required");
        }
        byte[] payload = configJson.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (payload.length > 256 * 1024) throw new IllegalArgumentException("Welcome configuration is too large");
        String sha = hex(digest().digest(payload));
        synchronized (UPLOAD_LOCK) {
            synchronized (LOCK) {
                MediaRecord existing = readMedia(mediaId);
                if (existing.media != PlaylistPolicy.Media.WELCOME_BANNER) {
                    throw new IllegalArgumentException("Media is not a welcome banner program");
                }
                File dir = directoryFor(mediaId);
                File payloadTmp = new File(dir, "payload.tmp");
                File recordTmp = new File(dir, "record.tmp");
                File payloadFile = new File(dir, "payload");
                File recordFile = new File(dir, "record");
                long now = System.currentTimeMillis();
                MediaRecord updated = new MediaRecord(mediaId, displayName, PlaylistPolicy.Media.WELCOME_BANNER,
                                                      payload.length, sha, null, 0, 0, payload.length, now);
                try {
                    try (FileOutputStream fos = new FileOutputStream(payloadTmp)) {
                        fos.write(payload);
                        fos.flush();
                        fos.getFD().sync();
                    }
                    writeFrame(recordTmp, encodeMedia(updated));
                    java.nio.file.Files.move(payloadTmp.toPath(), payloadFile.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    java.nio.file.Files.move(recordTmp.toPath(), recordFile.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    return readMedia(mediaId);
                } catch (IOException | RuntimeException e) {
                    delete(payloadTmp);
                    delete(recordTmp);
                    throw e;
                }
            }
        }
    }

    /** Rename an existing media item in-place without changing its mediaId, payload, or playlist links. */
    public MediaRecord renameMedia(String mediaId, String newDisplayName) throws IOException {
        requireMediaId(mediaId);
        if (newDisplayName == null) throw new IllegalArgumentException("Invalid display name");
        String cleaned = newDisplayName.trim();
        requireDisplayName(cleaned);
        synchronized (UPLOAD_LOCK) {
            synchronized (LOCK) {
                MediaRecord existing = readMedia(mediaId);
                String finalName = cleaned;
                if (existing.media == PlaylistPolicy.Media.VIDEO
                        || existing.media == PlaylistPolicy.Media.STILL_IMAGE
                        || existing.media == PlaylistPolicy.Media.AUDIO) {
                    int dot = existing.displayName != null ? existing.displayName.lastIndexOf('.') : -1;
                    if (dot > 0 && dot < existing.displayName.length() - 1) {
                        String ext = existing.displayName.substring(dot);
                        if (!finalName.toLowerCase(Locale.ROOT).endsWith(ext.toLowerCase(Locale.ROOT))) {
                            finalName = finalName + ext;
                        }
                    }
                }
                requireDisplayName(finalName);
                File dir = directoryFor(mediaId);
                File recordFile = new File(dir, "record");
                File recordTmp = new File(dir, "record.tmp");
                long prevModMs = recordFile.lastModified();
                MediaRecord updated = new MediaRecord(
                        existing.mediaId, finalName, existing.media, existing.sizeBytes, existing.sha256,
                        existing.stillFormat, existing.width, existing.height, existing.receivedBytes, existing.modifiedAtMs);
                try {
                    writeFrame(recordTmp, encodeMedia(updated));
                    java.nio.file.Files.move(recordTmp.toPath(), recordFile.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    if (prevModMs > 0L) recordFile.setLastModified(prevModMs);
                    return readMedia(mediaId);
                } catch (IOException | RuntimeException e) {
                    delete(recordTmp);
                    throw e;
                }
            }
        }
    }

    /** Read the persisted JSON configuration of an editable welcome banner program. */
    public WelcomeData readWelcome(String mediaId) throws IOException {
        requireMediaId(mediaId);
        synchronized (LOCK) {
            MediaRecord rec = readMedia(mediaId);
            if (rec.media != PlaylistPolicy.Media.WELCOME_BANNER) {
                throw new IllegalArgumentException("Media is not a welcome banner program");
            }
            File payloadFile = new File(directoryFor(mediaId), "payload");
            String json = new String(java.nio.file.Files.readAllBytes(payloadFile.toPath()),
                                     java.nio.charset.StandardCharsets.UTF_8);
            return new WelcomeData(rec.mediaId, rec.displayName, json);
        }
    }

    private MediaRecord importInternal(InputStream input, long expectedSize, String displayName,
                                        PlaylistPolicy.Media media, ImagePayload.Validator decoder) throws IOException {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(media, "media");
        long uploadLimit = decoder == null ? maxUploadBytes : Math.min(maxUploadBytes, ImagePayload.MAX_BYTES);
        requireDisplayName(displayName);
        if (expectedSize < -1) throw new IllegalArgumentException("Invalid expected size");
        if (expectedSize == 0) throw new UploadException(UploadException.Reason.EMPTY);
        if (expectedSize > uploadLimit) throw new UploadException(UploadException.Reason.TOO_LARGE);
        synchronized (UPLOAD_LOCK) {
            final long available;
            synchronized (LOCK) { available = quotaBytes - mediaBytes(); }
            if (available <= 0 || expectedSize > available) throw new UploadException(UploadException.Reason.QUOTA);
            String id = UUID.randomUUID().toString();
            File stage = new File(mediaDir, STAGE_PREFIX + id);
            File committed = directoryFor(id);
            if (!stage.mkdir()) throw new IOException("Cannot create media staging directory");
            try {
                MessageDigest hash = digest();
                long count = 0;
                try (FileOutputStream out = new FileOutputStream(new File(stage, "payload"))) {
                    byte[] buffer = new byte[64 * 1024];
                    for (;;) {
                        int len = input.read(buffer);
                        if (len == -1) break;
                        if (len == 0) {
                            int one = input.read();
                            if (one == -1) break;
                            buffer[0] = (byte) one;
                            len = 1;
                        }
                        if (uploadLimit - count < len) throw new UploadException(UploadException.Reason.TOO_LARGE);
                        if (available - count < len) throw new UploadException(UploadException.Reason.QUOTA);
                        if (expectedSize >= 0 && expectedSize - count < len) {
                            throw new UploadException(UploadException.Reason.LENGTH_MISMATCH);
                        }
                        hash.update(buffer, 0, len);
                        out.write(buffer, 0, len);
                        count += len;
                    }
                    if (expectedSize >= 0 && expectedSize != count) {
                        throw new UploadException(UploadException.Reason.LENGTH_MISMATCH);
                    }
                    if (count == 0) throw new UploadException(UploadException.Reason.EMPTY);
                    out.getFD().sync();
                }
                long sourceBytes=count;
                ImagePayload.Format format = null;
                int width = 0, height = 0;
                if (decoder != null) {
                    try {
                        File payload = new File(stage, "payload");
                        count=ImagePayload.canonicalizeStagedJpeg(payload,sourceBytes);
                        if(count!=sourceBytes) {
                            hash=digest();
                            try(InputStream canonical=new FileInputStream(payload)) {
                                byte[] buffer=new byte[64*1024];
                                for(int n;(n=canonical.read(buffer))!=-1;) hash.update(buffer,0,n);
                            }
                        }
                        format = ImagePayload.inspect(payload);
                        ImagePayload.Dimensions dimensions = decoder.decode(payload, format);
                        if (dimensions == null) throw new IOException("No decoded image");
                        width = dimensions.width;
                        height = dimensions.height;
                    } catch (ImagePayload.DimensionsExceeded oversized) {
                        throw new UploadException(UploadException.Reason.IMAGE_DIMENSIONS_EXCEEDED, oversized);
                    } catch (IOException | RuntimeException invalidImage) {
                        throw new UploadException(UploadException.Reason.INVALID_IMAGE, invalidImage);
                    }
                }
                MediaRecord record = new MediaRecord(id, displayName, media, count, hex(hash.digest()), format, width, height, sourceBytes);
                writeFrame(new File(stage, "record"), encodeMedia(record));
                synchronized (LOCK) { publish(stage, committed); }
                return record;
            } catch (IOException | RuntimeException failure) {
                cleanupAfterFailure(stage, failure);
                throw failure;
            }
        }
    }

    public List<MediaRecord> media() throws IOException {
        synchronized (LOCK) {
            List<MediaRecord> records = new ArrayList<>();
            File[] files = files(mediaDir);
            Arrays.sort(files);
            for (File dir : files) {
                String name = dir.getName();
                if (!name.startsWith(MEDIA_PREFIX)) continue;
                String id = name.substring(MEDIA_PREFIX.length());
                if (!validMediaId(id)) continue;
                try {
                    records.add(readMedia(id));
                } catch (IOException corrupt) {
                    // Do not expose incomplete/damaged imported records. Payload still counts against quota.
                }
            }
            records.sort((a, b) -> {
                int cmp = Long.compare(b.modifiedAtMs, a.modifiedAtMs);
                return cmp != 0 ? cmp : a.mediaId.compareTo(b.mediaId);
            });
            return Collections.unmodifiableList(records);
        }
    }

    /** Internal playback adapter only: never send this local file path over HTTP. */
    private File resolveMediaFile(String mediaId) throws IOException {
        synchronized (LOCK) {
            File intendedDir = directoryFor(mediaId);
            File canonicalDir = intendedDir.getCanonicalFile();
            File payload = new File(intendedDir, "payload");
            File canonicalPayload = payload.getCanonicalFile();
            File record = new File(intendedDir, "record");
            if (!canonicalDir.equals(intendedDir) || !canonicalPayload.equals(payload)
                    || !record.equals(record.getCanonicalFile())) {
                throw new IOException("Invalid media file location");
            }
            if (!intendedDir.exists()) throw new MediaNotFoundException();
            readMedia(mediaId);
            return canonicalPayload;
        }
    }

    public InputStream openMedia(String mediaId) throws IOException {
        MediaHold hold = holdMedia(mediaId);
        try {
            return new FilterInputStream(new FileInputStream(hold.file)) {
                @Override public void close() throws IOException {
                    try { super.close(); } finally { hold.close(); }
                }
            };
        } catch (IOException | RuntimeException failure) {
            hold.close();
            throw failure;
        }
    }

    public MediaHold holdMedia(String mediaId) throws IOException {
        synchronized (LOCK) {
            File file = resolveMediaFile(mediaId);
            Integer count = ACTIVE.get(file);
            if (count != null && count == Integer.MAX_VALUE) throw new IOException("Too many media holds");
            ACTIVE.put(file, count == null ? 1 : count + 1);
            return new MediaHold(file);
        }
    }

    /**
     * Require a valid still image before serving an older, previously unvalidated asset to playback.
     * Existing verified metadata is trusted only within the application's private managed media root.
     */
    public MediaHold holdImage(String mediaId, ImagePayload.Validator decoder) throws IOException {
        Objects.requireNonNull(decoder, "decoder");
        MediaHold hold = holdMedia(mediaId);
        try {
            MediaRecord record = readMedia(mediaId);
            if (record.media != PlaylistPolicy.Media.STILL_IMAGE) throw new IOException("Managed media is not a still image");
            hold.format = record.stillFormat;
            if (hold.format == null) {
                try {
                    hold.format = ImagePayload.inspect(hold.file);
                    if (decoder.decode(hold.file, hold.format) == null) {
                        throw new IOException("No decoded image");
                    }
                } catch (IOException | RuntimeException invalid) {
                    throw new UploadException(UploadException.Reason.INVALID_IMAGE, invalid);
                }
            }
            return hold;
        } catch (IOException | RuntimeException failure) {
            hold.close();
            throw failure;
        }
    }

    public Storage storage() throws IOException {
        synchronized (LOCK) {
            long total = mediaDir.getTotalSpace(), available = mediaDir.getUsableSpace();
            if (total <= 0 || available < 0 || available > total) {
                throw new IOException("Managed storage capacity unavailable");
            }
            return new Storage(available, total, mediaBytes(), quotaBytes);
        }
    }

    public void deleteMedia(String mediaId) throws IOException {
        synchronized (LOCK) {
            File path = resolveMediaFile(mediaId);
            for (Item item : loadPlaylist().items) {
                if (item.mediaId.equals(mediaId)) throw new MediaInUseException(false);
            }
            if (ACTIVE.containsKey(path)) throw new MediaInUseException(true);
            File trash = new File(mediaDir, TRASH_PREFIX + UUID.randomUUID());
            publish(path.getParentFile(), trash);
            // Once removed from the managed library, a cleanup failure is not a failed logical delete.
            // Charge remaining trash bytes and retry cleanup on restart.
            try { deleteStage(trash); } catch (IOException deferred) { /* restart will retry */ }
        }
    }

    public Snapshot readPlaylist() throws IOException {
        synchronized (LOCK) { return loadPlaylist(); }
    }

    public DevicePlayerSettingsStore.Snapshot readPlayerSettings() throws IOException {
        synchronized (LOCK) { return loadSettings(); }
    }

    public PlaybackSnapshot readPlaybackConfig() throws IOException {
        synchronized (LOCK) {
            Snapshot playlist = loadPlaylist();
            DevicePlayerSettingsStore.Snapshot settings = loadSettings();
            return new PlaybackSnapshot(playlist, settings, buildPolicy(playlist, settings));
        }
    }

    public Snapshot savePlaylist(long expectedVersion, List<Item> items) throws IOException {
        synchronized (LOCK) {
            Snapshot current = loadPlaylist();
            if (current.playlistVersion != expectedVersion) {
                throw new VersionConflictException(current.playlistVersion);
            }
            Snapshot next = new Snapshot(nextVersion(playlistDir, current.playlistVersion), items);
            List<PlaylistPolicy.Entry> entries = policyEntries(next);
            new PlaylistPolicy.Config(entries, PlaylistPolicy.Mode.LIST, Collections.emptyMap());
            DevicePlayerSettingsStore.Snapshot settings = loadSettings();
            try {
                new PlaylistPolicy.Config(entries, settings.repeatMode, settings.customNext);
            } catch (IllegalArgumentException conflict) {
                throw new CustomReferenceConflictException(conflict);
            }
            commit(playlistDir, next.playlistVersion, encodePlaylist(next));
            return next;
        }
    }

    public DevicePlayerSettingsStore.Snapshot savePlayerSettings(long expectedSettingsVersion, PlaylistPolicy.Mode repeatMode,
                                                                  Map<String, String> customNext) throws IOException {
        return savePlayerSettings(expectedSettingsVersion, repeatMode, customNext, null);
    }

    public DevicePlayerSettingsStore.Snapshot savePlayerSettings(long expectedSettingsVersion, PlaylistPolicy.Mode repeatMode,
                                                                  Map<String, String> customNext,
                                                                  Integer imageDurationMs) throws IOException {
        return savePlayerSettings(expectedSettingsVersion, repeatMode, customNext, imageDurationMs, null);
    }

    public DevicePlayerSettingsStore.Snapshot savePlayerSettings(long expectedSettingsVersion, PlaylistPolicy.Mode repeatMode,
                                                                  Map<String, String> customNext, Integer imageDurationMs,
                                                                  DevicePlayerSettingsStore.DisplayMode displayMode)
            throws IOException {
        return savePlayerSettings(expectedSettingsVersion,repeatMode,customNext,imageDurationMs,displayMode,null);
    }

    public DevicePlayerSettingsStore.Snapshot savePlayerSettings(long expectedSettingsVersion, PlaylistPolicy.Mode repeatMode,
                                                                  Map<String, String> customNext, Integer imageDurationMs,
                                                                  DevicePlayerSettingsStore.DisplayMode displayMode,
                                                                  Integer transitionDurationMs) throws IOException {
        return savePlayerSettings(expectedSettingsVersion,repeatMode,customNext,imageDurationMs,displayMode,transitionDurationMs,null);
    }

    public DevicePlayerSettingsStore.Snapshot savePlayerSettings(long expectedSettingsVersion, PlaylistPolicy.Mode repeatMode,
                                                                  Map<String, String> customNext, Integer imageDurationMs,
                                                                  DevicePlayerSettingsStore.DisplayMode displayMode,
                                                                  Integer transitionDurationMs,
                                                                  Boolean autoPlay) throws IOException {
        return savePlayerSettings(expectedSettingsVersion,repeatMode,customNext,imageDurationMs,displayMode,transitionDurationMs,autoPlay,null,null);
    }

    public DevicePlayerSettingsStore.Snapshot savePlayerSettings(long expectedSettingsVersion, PlaylistPolicy.Mode repeatMode,
                                                                  Map<String, String> customNext, Integer imageDurationMs,
                                                                  DevicePlayerSettingsStore.DisplayMode displayMode,
                                                                  Integer transitionDurationMs,
                                                                  Boolean autoPlay, Integer welcomeDurationMs,
                                                                  Integer ndiDurationMs) throws IOException {
        synchronized (LOCK) {
            DevicePlayerSettingsStore.Snapshot current = loadSettings();
            if (current.settingsVersion != expectedSettingsVersion) throw new VersionConflictException(current.settingsVersion);
            DevicePlayerSettingsStore.Snapshot next = new DevicePlayerSettingsStore.Snapshot(
                nextVersion(settingsDir, current.settingsVersion), repeatMode, customNext,
                imageDurationMs == null ? current.imageDurationMs : imageDurationMs,
                displayMode == null ? current.displayMode : displayMode,
                transitionDurationMs == null ? current.transitionDurationMs : transitionDurationMs,
                autoPlay == null ? current.autoPlay : autoPlay,
                welcomeDurationMs == null ? current.welcomeDurationMs : welcomeDurationMs,
                ndiDurationMs == null ? current.ndiDurationMs : ndiDurationMs);
            buildPolicy(loadPlaylist(), next);
            commit(settingsDir, next.settingsVersion, encodeSettings(next));
            return next;
        }
    }

    public PlaylistPolicy.Config toPolicyConfig(Snapshot playlist, DevicePlayerSettingsStore.Snapshot settings)
            throws IOException {
        synchronized (LOCK) { return buildPolicy(playlist, settings); }
    }

    public static String newEntryId() {
        return UUID.randomUUID().toString();
    }

    public static String modeName(PlaylistPolicy.Mode mode) {
        switch (mode) {
            case LIST: return "list";
            case SINGLE: return "single";
            case RETURN_FIRST: return "returnFirst";
            case CUSTOM: return "custom";
            case ON_DEMAND: return "onDemand";
            default: throw new AssertionError(mode);
        }
    }

    public static PlaylistPolicy.Mode parseMode(String mode) {
        if ("list".equals(mode)) return PlaylistPolicy.Mode.LIST;
        if ("single".equals(mode)) return PlaylistPolicy.Mode.SINGLE;
        if ("returnFirst".equals(mode)) return PlaylistPolicy.Mode.RETURN_FIRST;
        if ("custom".equals(mode)) return PlaylistPolicy.Mode.CUSTOM;
        if ("onDemand".equals(mode)) return PlaylistPolicy.Mode.ON_DEMAND;
        throw new IllegalArgumentException("Invalid mode");
    }

    private PlaylistPolicy.Config buildPolicy(Snapshot playlist, DevicePlayerSettingsStore.Snapshot settings)
            throws IOException {
        if (settings.customNext.size() > MAX_ITEMS) throw new IllegalArgumentException("Too many custom rules");
        return new PlaylistPolicy.Config(policyEntries(playlist), settings.repeatMode, settings.customNext);
    }

    private List<PlaylistPolicy.Entry> policyEntries(Snapshot playlist) throws IOException {
        if (playlist.items.size() > MAX_ITEMS) throw new IllegalArgumentException("Playlist entry limit exceeded");
        Map<String, PlaylistPolicy.Media> types = new HashMap<>();
        List<PlaylistPolicy.Entry> entries = new ArrayList<>();
        for (Item item : playlist.items) {
            PlaylistPolicy.Media type = types.get(item.mediaId);
            if (type == null) {
                type = readMedia(item.mediaId).media;
                types.put(item.mediaId, type);
            }
            entries.add(new PlaylistPolicy.Entry(item.entryId, type));
        }
        return entries;
    }

    private static NavigableMap<Long, File> revisionFiles(File dir) throws IOException {
        NavigableMap<Long, File> versions = new TreeMap<>(Collections.reverseOrder());
        for (File file : files(dir)) {
            String name = file.getName();
            if (!name.startsWith(LIST_PREFIX)) continue;
            try {
                long revision = Long.parseLong(name.substring(LIST_PREFIX.length()));
                if (revision >= 0 && name.equals(fileName(revision))) versions.put(revision, file);
            } catch (NumberFormatException ignored) {}
        }
        return versions;
    }

    private static long nextVersion(File dir, long committed) throws IOException {
        NavigableMap<Long, File> versions = revisionFiles(dir);
        long highWater = versions.isEmpty() ? committed : Math.max(committed, versions.firstKey());
        if (highWater == Long.MAX_VALUE) throw new IOException("Revision exhausted");
        return highWater + 1;
    }

    private static File headFile(File dir) { return new File(dir, "head"); }

    private static void commit(File dir, long version, byte[] payload) throws IOException {
        File stage = new File(dir, STAGE_PREFIX + UUID.randomUUID());
        try {
            writeFrame(stage, payload);
            publish(stage, new File(dir, fileName(version)));
            writeHead(dir, version);
        } catch (IOException | RuntimeException failure) {
            cleanupAfterFailure(stage, failure);
            throw failure;
        }
    }

    private static void writeHead(File dir, long version) throws IOException {
        File stage = new File(dir, STAGE_PREFIX + UUID.randomUUID());
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeInt(HEAD_MAGIC);
                out.writeLong(version);
            }
            writeFrame(stage, bytes.toByteArray());
            if (!stage.renameTo(headFile(dir))) throw new IOException("Cannot advance revision head");
        } catch (IOException | RuntimeException failure) {
            cleanupAfterFailure(stage, failure);
            throw failure;
        }
    }

    private static final class Head {
        final long version;
        final boolean legacy;
        Head(long version, boolean legacy) { this.version = version; this.legacy = legacy; }
    }

    private static Head readHead(File dir, boolean allowLegacy) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(readFrame(headFile(dir))))) {
            int magic = in.readInt();
            if (magic != HEAD_MAGIC && (!allowLegacy || magic != LEGACY_HEAD_MAGIC)) {
                throw new IOException("Invalid revision head");
            }
            long version = in.readLong();
            if (version < 0 || in.read() != -1) throw new IOException("Invalid revision head version");
            return new Head(version, magic == LEGACY_HEAD_MAGIC);
        }
    }

    private void initialize() throws IOException {
        try {
            boolean settingsHead = headFile(settingsDir).exists();
            boolean playlistHead = headFile(playlistDir).exists();
            boolean newPlaylist = !playlistHead && revisionFiles(playlistDir).isEmpty();
            if (newPlaylist && !settingsHead && revisionFiles(settingsDir).isEmpty()) {
                // New-store partial initialization fails closed rather than guessing a missing head.
                DevicePlayerSettingsStore.Snapshot initial = new DevicePlayerSettingsStore.Snapshot(
                    0, PlaylistPolicy.Mode.LIST, Collections.emptyMap(), DevicePlayerSettingsStore.DEFAULT_IMAGE_DURATION_MS,
                    DevicePlayerSettingsStore.DEFAULT_DISPLAY_MODE);
                commit(settingsDir, 0, encodeSettings(initial));
                commit(playlistDir, 0, encodePlaylist(new Snapshot(0, Collections.emptyList())));
            } else if (!playlistHead) {
                // Do not treat a previously committed C04 repository with a lost head as empty.
                throw new IOException("Missing committed playlist pointer");
            } else {
                Head head = readHead(playlistDir, true);
                long version = head.version;
                LegacyOrCurrent decoded = readPlaylistRevision(head);
                if (!settingsHead) {
                    if (!decoded.legacy || !revisionFiles(settingsDir).isEmpty()) {
                        throw new IOException("Missing committed settings pointer");
                    }
                    List<PlaylistPolicy.Entry> entries = policyEntries(decoded.playlist);
                    new PlaylistPolicy.Config(entries, PlaylistPolicy.Mode.LIST, Collections.emptyMap());
                    Set<String> validIds = new HashSet<>();
                    for (PlaylistPolicy.Entry entry : entries) validIds.add(entry.id);
                    Map<String, String> validRules = new LinkedHashMap<>();
                    for (Map.Entry<String, String> jump : decoded.rules.entrySet()) {
                        if (validIds.contains(jump.getKey()) && validIds.contains(jump.getValue())) {
                            validRules.put(jump.getKey(), jump.getValue());
                        }
                    }
                    DevicePlayerSettingsStore.Snapshot imported = new DevicePlayerSettingsStore.Snapshot(
                        0, decoded.mode, validRules, DevicePlayerSettingsStore.DEFAULT_IMAGE_DURATION_MS,
                        DevicePlayerSettingsStore.DEFAULT_DISPLAY_MODE);
                    commit(settingsDir, 0, encodeSettings(imported));
                }
                SettingsRevision loaded = readSettingsRevision();
                DevicePlayerSettingsStore.Snapshot settings = loaded.settings;
                buildPolicy(decoded.playlist, settings);
                if (loaded.legacy) {
                    long upgradedVersion = nextVersion(settingsDir, settings.settingsVersion);
                    settings = new DevicePlayerSettingsStore.Snapshot(upgradedVersion, settings.repeatMode,
                            settings.customNext, settings.imageDurationMs, settings.displayMode,
                            settings.transitionDurationMs, settings.autoPlay);
                    commit(settingsDir, upgradedVersion, encodeSettings(settings));
                }
                if (decoded.legacy) {
                    long migratedVersion = nextVersion(playlistDir, version);
                    Snapshot migrated = new Snapshot(migratedVersion, decoded.playlist.items);
                    commit(playlistDir, migratedVersion, encodePlaylist(migrated));
                }
            }
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new StoreUnavailableException("Store initialization failed; files retained", invalid);
        } catch (IOException invalid) {
            if (invalid instanceof StoreUnavailableException) throw invalid;
            throw new StoreUnavailableException("Store initialization failed; files retained", invalid);
        }
    }

    private Snapshot loadPlaylist() throws IOException {
        try {
            LegacyOrCurrent decoded = readPlaylistRevision(readHead(playlistDir, false));
            if (decoded.legacy) throw new IOException("Migration not committed");
            new PlaylistPolicy.Config(policyEntries(decoded.playlist), PlaylistPolicy.Mode.LIST, Collections.emptyMap());
            return decoded.playlist;
        } catch (IOException | IllegalArgumentException | NullPointerException corrupt) {
            throw new StoreUnavailableException("Committed playlist revision unavailable", corrupt);
        }
    }

    private DevicePlayerSettingsStore.Snapshot loadSettings() throws IOException {
        SettingsRevision loaded = readSettingsRevision();
        if (loaded.legacy) throw new StoreUnavailableException("Player settings migration is not committed", null);
        return loaded.settings;
    }

    private SettingsRevision readSettingsRevision() throws IOException {
        try {
            long version = readHead(settingsDir, false).version;
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(
                    readFrame(new File(settingsDir, fileName(version)))))) {
                int magic = in.readInt();
                if ((magic != SETTINGS_MAGIC && magic != AUTOPLAY_SETTINGS_MAGIC && magic != TRANSITION_SETTINGS_MAGIC && magic != DISPLAY_SETTINGS_MAGIC && magic != DURATION_SETTINGS_MAGIC && magic != LEGACY_SETTINGS_MAGIC)
                        || in.readLong() != version) {
                    throw new IOException("Bad settings version");
                }
                boolean legacy = magic != SETTINGS_MAGIC;
                PlaylistPolicy.Mode mode = parseMode(in.readUTF());
                Map<String, String> jumps = readRules(in);
                int duration = magic == LEGACY_SETTINGS_MAGIC ? DevicePlayerSettingsStore.DEFAULT_IMAGE_DURATION_MS : in.readInt();
                DevicePlayerSettingsStore.DisplayMode displayMode = (magic==SETTINGS_MAGIC || magic==AUTOPLAY_SETTINGS_MAGIC || magic==TRANSITION_SETTINGS_MAGIC || magic==DISPLAY_SETTINGS_MAGIC)
                    ? DevicePlayerSettingsStore.parseDisplayMode(in.readUTF()) : DevicePlayerSettingsStore.DEFAULT_DISPLAY_MODE;
                int transition = (magic==SETTINGS_MAGIC || magic==AUTOPLAY_SETTINGS_MAGIC || magic==TRANSITION_SETTINGS_MAGIC)
                    ? in.readInt() : DevicePlayerSettingsStore.DEFAULT_TRANSITION_DURATION_MS;
                boolean autoPlay = (magic==SETTINGS_MAGIC || magic==AUTOPLAY_SETTINGS_MAGIC)
                    ? in.readBoolean() : DevicePlayerSettingsStore.DEFAULT_AUTO_PLAY;
                int welcomeDuration = magic==SETTINGS_MAGIC ? in.readInt() : DevicePlayerSettingsStore.DEFAULT_WELCOME_DURATION_MS;
                int ndiDuration = magic==SETTINGS_MAGIC ? in.readInt() : DevicePlayerSettingsStore.DEFAULT_NDI_DURATION_MS;
                if (in.read() != -1) throw new IOException("Trailing settings bytes");
                return new SettingsRevision(new DevicePlayerSettingsStore.Snapshot(version, mode, jumps, duration, displayMode, transition, autoPlay, welcomeDuration, ndiDuration), legacy);
            }
        } catch (IOException | IllegalArgumentException | NullPointerException corrupt) {
            throw new StoreUnavailableException("Committed settings revision unavailable", corrupt);
        }
    }

    private static final class SettingsRevision {
        final DevicePlayerSettingsStore.Snapshot settings;
        final boolean legacy;
        SettingsRevision(DevicePlayerSettingsStore.Snapshot settings, boolean legacy) {
            this.settings = settings;
            this.legacy = legacy;
        }
    }

    private LegacyOrCurrent readPlaylistRevision(Head head) throws IOException {
        long version = head.version;
        File revision = new File(playlistDir, fileName(version));
        if (head.legacy && version == 0 && !revision.exists()) {
            return new LegacyOrCurrent(new Snapshot(0, Collections.emptyList()), true,
                                       PlaylistPolicy.Mode.LIST, Collections.emptyMap());
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(readFrame(revision)))) {
            int magic = in.readInt();
            if ((magic != LIST_MAGIC && magic != LEGACY_LIST_MAGIC) || in.readLong() != version) {
                throw new IOException("Invalid playlist revision format");
            }
            boolean legacy = magic == LEGACY_LIST_MAGIC;
            if (legacy != head.legacy) throw new IOException("Playlist head and revision schema mismatch");
            PlaylistPolicy.Mode mode = legacy ? parseMode(in.readUTF()) : PlaylistPolicy.Mode.LIST;
            int count = boundedCount(in.readInt());
            List<Item> items = new ArrayList<>();
            for (int i = 0; i < count; i++) items.add(new Item(in.readUTF(), in.readUTF()));
            Map<String, String> jumps = legacy ? readRules(in) : Collections.emptyMap();
            if (in.read() != -1) throw new IOException("Unexpected playlist bytes");
            return new LegacyOrCurrent(new Snapshot(version, items), legacy, mode, jumps);
        }
    }

    private static Map<String, String> readRules(DataInputStream in) throws IOException {
        int links = boundedCount(in.readInt());
        Map<String, String> jumps = new LinkedHashMap<>();
        for (int i = 0; i < links; i++) {
            if (jumps.put(in.readUTF(), in.readUTF()) != null) throw new IOException("Duplicate jump key");
        }
        return jumps;
    }

    private static byte[] encodePlaylist(Snapshot snapshot) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(LIST_MAGIC);
            out.writeLong(snapshot.playlistVersion);
            out.writeInt(snapshot.items.size());
            for (Item item : snapshot.items) {
                out.writeUTF(item.entryId);
                out.writeUTF(item.mediaId);
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] encodeSettings(DevicePlayerSettingsStore.Snapshot settings) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(SETTINGS_MAGIC);
            out.writeLong(settings.settingsVersion);
            out.writeUTF(modeName(settings.repeatMode));
            out.writeInt(settings.customNext.size());
            for (Map.Entry<String, String> jump : settings.customNext.entrySet()) {
                out.writeUTF(jump.getKey());
                out.writeUTF(jump.getValue());
            }
            out.writeInt(settings.imageDurationMs);
            out.writeUTF(DevicePlayerSettingsStore.displayModeName(settings.displayMode));
            out.writeInt(settings.transitionDurationMs);
            out.writeBoolean(settings.autoPlay);
            out.writeInt(settings.welcomeDurationMs);
            out.writeInt(settings.ndiDurationMs);
        }
        return bytes.toByteArray();
    }

    private static final class LegacyOrCurrent {
        final Snapshot playlist;
        final boolean legacy;
        final PlaylistPolicy.Mode mode;
        final Map<String, String> rules;
        LegacyOrCurrent(Snapshot playlist, boolean legacy, PlaylistPolicy.Mode mode, Map<String, String> rules) {
            this.playlist = playlist;
            this.legacy = legacy;
            this.mode = mode;
            this.rules = rules;
        }
    }

    private static int boundedCount(int count) throws IOException {
        if (count < 0 || count > MAX_ITEMS) throw new IOException("Invalid item count");
        return count;
    }

    private static byte[] encodeMedia(MediaRecord record) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(record.stillFormat == null ? MEDIA_MAGIC : VERIFIED_MEDIA_MAGIC);
            out.writeUTF(record.mediaId);
            out.writeUTF(record.displayName);
            out.writeUTF(record.media.name());
            out.writeLong(record.sizeBytes);
            out.writeUTF(record.sha256);
            if (record.stillFormat != null) {
                out.writeUTF(record.stillFormat.name());
                out.writeInt(record.width);
                out.writeInt(record.height);
            }
        }
        return bytes.toByteArray();
    }

    private MediaRecord readMedia(String id) throws IOException {
        File dir = directoryFor(id);
        if (!dir.exists()) throw new MediaNotFoundException();
        File payload = new File(dir, "payload");
        File record = new File(dir, "record");
        if (!dir.equals(dir.getCanonicalFile()) || !payload.equals(payload.getCanonicalFile())
                || !record.equals(record.getCanonicalFile())) {
            throw new IOException("Invalid media file location");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(readFrame(record)))) {
            int magic = in.readInt();
            if ((magic != MEDIA_MAGIC && magic != VERIFIED_MEDIA_MAGIC) || !id.equals(in.readUTF())) {
                throw new IOException("Invalid media identity");
            }
            String name = in.readUTF();
            requireDisplayName(name);
            PlaylistPolicy.Media media = PlaylistPolicy.Media.valueOf(in.readUTF());
            long size = in.readLong();
            String hash = in.readUTF();
            ImagePayload.Format format = null;
            int width = 0, height = 0;
            if (magic == VERIFIED_MEDIA_MAGIC) {
                if (media != PlaylistPolicy.Media.STILL_IMAGE) throw new IOException("Invalid image metadata type");
                format = ImagePayload.Format.valueOf(in.readUTF());
                ImagePayload.Dimensions dimensions = new ImagePayload.Dimensions(in.readInt(), in.readInt());
                width = dimensions.width;
                height = dimensions.height;
            }
            if (size <= 0 || !payload.isFile() || payload.length() != size
                    || !hash.matches("[a-f0-9]{64}") || in.read() != -1) {
                throw new IOException("Invalid or incomplete media record");
            }
            long modMs = Math.max(payload.lastModified(), record.lastModified());
            return new MediaRecord(id, name, media, size, hash, format, width, height, size, modMs);
        } catch (IllegalArgumentException corrupt) {
            throw new IOException("Invalid media record", corrupt);
        }
    }

    private long mediaBytes() throws IOException {
        long total = 0;
        for (File dir : files(mediaDir)) {
            if (!dir.getName().startsWith(MEDIA_PREFIX) && !dir.getName().startsWith(TRASH_PREFIX)) continue;
            long size = new File(dir, "payload").length();
            if (Long.MAX_VALUE - total < size) return Long.MAX_VALUE;
            total += size;
        }
        return total;
    }

    private static void writeFrame(File file, byte[] bytes) throws IOException {
        if (bytes.length > MAX_RECORD) throw new IOException("Metadata limit exceeded");
        try (FileOutputStream fos = new FileOutputStream(file);
             DataOutputStream out = new DataOutputStream(fos)) {
            out.writeInt(bytes.length);
            out.write(bytes);
            out.write(digest().digest(bytes));
            out.flush();
            fos.getFD().sync();
        }
    }

    private static byte[] readFrame(File file) throws IOException {
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            int size = in.readInt();
            if (size <= 0 || size > MAX_RECORD || file.length() != 4L + size + 32L) {
                throw new IOException("Invalid metadata length");
            }
            byte[] data = new byte[size];
            byte[] hash = new byte[32];
            in.readFully(data);
            in.readFully(hash);
            if (!MessageDigest.isEqual(hash, digest().digest(data))) throw new IOException("Metadata checksum mismatch");
            return data;
        }
    }

    private static void publish(File from, File to) throws IOException {
        if (to.exists() || !from.renameTo(to)) throw new IOException("Cannot publish staged file/directory");
    }

    private static void cleanupAfterFailure(File stage, Throwable failure) {
        try { deleteStage(stage); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
    }

    private void cleanupTrash() throws IOException {
        for (File file : files(mediaDir)) {
            if (file.getName().startsWith(TRASH_PREFIX)) {
                try { deleteStage(file); } catch (IOException deferred) { /* still charged */ }
            }
        }
    }

    private static void ensureManagedDir(File directory) throws IOException {
        if (!directory.equals(directory.getCanonicalFile())) throw new IOException("Managed directory is redirected");
    }

    private static void cleanupStages(File parent) throws IOException {
        for (File candidate : files(parent)) {
            if (candidate.getName().startsWith(STAGE_PREFIX)) deleteStage(candidate);
        }
    }

    private static void deleteStage(File stage) throws IOException {
        if (stage.isDirectory() && stage.getCanonicalFile().equals(stage)) {
            // Stage schema has only these two files; never recursively traverse arbitrary data.
            delete(new File(stage, "payload"));
            delete(new File(stage, "record"));
        }
        delete(stage);
    }

    private static void delete(File file) throws IOException {
        if (file.exists() && !file.delete()) throw new IOException("Cannot remove staging file");
    }

    private static File[] files(File dir) throws IOException {
        File[] entries = dir.listFiles();
        if (entries == null) throw new IOException("Cannot list store directory");
        return entries;
    }

    private static void ensureDir(File dir) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("Cannot create store directory");
    }

    private File directoryFor(String id) {
        requireMediaId(id);
        return new File(mediaDir, MEDIA_PREFIX + id);
    }

    private static String fileName(long version) { return LIST_PREFIX + version; }

    private static boolean validMediaId(String id) {
        return id != null && id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    }

    private static void requireMediaId(String id) {
        if (!validMediaId(id)) throw new IllegalArgumentException("Invalid media ID");
    }

    private static void requireDisplayName(String value) {
        if (value == null || value.trim().isEmpty() || value.length() > 512) {
            throw new IllegalArgumentException("Invalid display name");
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) throw new IllegalArgumentException("Control in display name");
        }
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException unavailable) { throw new AssertionError(unavailable); }
    }

    private static String hex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] result = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            result[i * 2] = digits[(bytes[i] >>> 4) & 15];
            result[i * 2 + 1] = digits[bytes[i] & 15];
        }
        return new String(result);
    }

    /** Estimates uncompressed total bytes for progress reporting during full ZIP backup. */
    public long estimateFullBackupBytes() {
        synchronized (LOCK) {
            return dirBytes(mediaDir) + dirBytes(playlistDir) + dirBytes(settingsDir) + 4096L;
        }
    }

    private static long dirBytes(File dir) {
        if (!dir.isDirectory()) return 0L;
        File[] children = dir.listFiles();
        if (children == null) return 0L;
        long sum = 0L;
        for (File c : children) {
            String name = c.getName();
            if (name.startsWith(STAGE_PREFIX) || name.startsWith(TRASH_PREFIX)) continue;
            if (c.isDirectory()) sum += dirBytes(c);
            else if (c.isFile()) sum += c.length();
        }
        return sum;
    }

    /** Streams configJson + mediaDir + playlistDir + settingsDir into a ZIP archive. */
    public void exportFullZip(OutputStream out, byte[] configJsonBytes) throws IOException {
        synchronized (UPLOAD_LOCK) {
            synchronized (LOCK) {
                java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(new BufferedOutputStream(out, 65536));
                zos.setLevel(0); // Store mode: media files (MP4/JPG/PNG) are already compressed, zero CPU waste & exact progress!
                if (configJsonBytes != null && configJsonBytes.length > 0) {
                    zos.putNextEntry(new java.util.zip.ZipEntry("zhibo-config.json"));
                    zos.write(configJsonBytes);
                    zos.closeEntry();
                }
                addDirectoryToZip(zos, mediaDir, "store/media");
                addDirectoryToZip(zos, playlistDir, "store/playlists");
                addDirectoryToZip(zos, settingsDir, "store/player-settings");
                zos.finish();
                zos.flush();
            }
        }
    }

    private static void addDirectoryToZip(java.util.zip.ZipOutputStream zos, File dir, String prefix) throws IOException {
        if (!dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        byte[] buf = new byte[65536];
        for (File child : children) {
            String name = child.getName();
            if (name.startsWith(STAGE_PREFIX) || name.startsWith(TRASH_PREFIX)) continue;
            String entryPath = prefix + "/" + name;
            if (child.isDirectory()) {
                addDirectoryToZip(zos, child, entryPath);
            } else if (child.isFile()) {
                zos.putNextEntry(new java.util.zip.ZipEntry(entryPath));
                try (InputStream in = new BufferedInputStream(new FileInputStream(child), 65536)) {
                    int n;
                    while ((n = in.read(buf)) != -1) zos.write(buf, 0, n);
                }
                zos.closeEntry();
            }
        }
    }

    /**
     * Restores mediaDir, playlistDir, and settingsDir from a full backup ZIP.
     * Returns the embedded zhibo-config.json string if present, or null.
     */
    public String restoreFromFullZip(InputStream in) throws IOException {
        synchronized (UPLOAD_LOCK) {
            synchronized (LOCK) {
                File base = mediaDir.getParentFile();
                if (base == null) throw new IOException("Invalid store base");
                File stage = new File(base, ".restore-stage-" + System.currentTimeMillis());
                ensureDir(stage);
                String configJson = null;
                boolean sawStoreEntry = false;
                try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(new BufferedInputStream(in, 65536))) {
                    byte[] buf = new byte[65536];
                    java.util.zip.ZipEntry entry;
                    while ((entry = zis.getNextEntry()) != null) {
                        String rawName = entry.getName();
                        if (rawName == null || rawName.contains("..") || rawName.startsWith("/") || rawName.startsWith("\\")) {
                            throw new IOException("Invalid entry in backup archive");
                        }
                        if ("zhibo-config.json".equals(rawName)) {
                            ByteArrayOutputStream baos = new ByteArrayOutputStream();
                            int n;
                            while ((n = zis.read(buf)) != -1) {
                                if (baos.size() + n > 512 * 1024) throw new IOException("Config entry too large");
                                baos.write(buf, 0, n);
                            }
                            configJson = new String(baos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                        } else if (rawName.startsWith("store/media/") || rawName.startsWith("store/playlists/")
                                || rawName.startsWith("store/player-settings/")) {
                            sawStoreEntry = true;
                            String rel = rawName.substring("store/".length());
                            File dst = new File(stage, rel).getCanonicalFile();
                            String stageCanon = stage.getCanonicalPath() + File.separator;
                            if (!dst.getPath().startsWith(stageCanon)) {
                                throw new IOException("Zip path traversal rejected");
                            }
                            if (entry.isDirectory()) {
                                ensureDir(dst);
                            } else {
                                File parent = dst.getParentFile();
                                if (parent != null) ensureDir(parent);
                                try (FileOutputStream fos = new FileOutputStream(dst)) {
                                    int n;
                                    while ((n = zis.read(buf)) != -1) fos.write(buf, 0, n);
                                    fos.getFD().sync();
                                }
                            }
                        }
                        zis.closeEntry();
                    }
                } catch (IOException e) {
                    deleteRecursively(stage);
                    throw e;
                }

                if (!sawStoreEntry && configJson == null) {
                    deleteRecursively(stage);
                    throw new IOException("不是有效的智播系统全量备份包");
                }

                // Replace store directories atomically-ish under LOCK
                ACTIVE.clear();
                clearDirectoryContents(mediaDir);
                clearDirectoryContents(playlistDir);
                clearDirectoryContents(settingsDir);
                copyTree(new File(stage, "media"), mediaDir);
                copyTree(new File(stage, "playlists"), playlistDir);
                copyTree(new File(stage, "player-settings"), settingsDir);
                deleteRecursively(stage);
                initialize();
                return configJson;
            }
        }
    }

    /** Deletes all media, playlists, and player settings and re-initializes an empty store. */
    public void resetAll() throws IOException {
        synchronized (UPLOAD_LOCK) {
            synchronized (LOCK) {
                ACTIVE.clear();
                clearDirectoryContents(mediaDir);
                clearDirectoryContents(playlistDir);
                clearDirectoryContents(settingsDir);
                initialize();
            }
        }
    }

    private static void clearDirectoryContents(File dir) {
        if (!dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File c : children) deleteRecursively(c);
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursively(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static void copyTree(File src, File dst) throws IOException {
        if (!src.isDirectory()) return;
        ensureDir(dst);
        File[] children = src.listFiles();
        if (children == null) return;
        for (File c : children) {
            File target = new File(dst, c.getName());
            if (c.isDirectory()) {
                copyTree(c, target);
            } else if (c.isFile()) {
                if (!c.renameTo(target)) {
                    byte[] buf = new byte[65536];
                    try (InputStream in = new FileInputStream(c); FileOutputStream out = new FileOutputStream(target)) {
                        int n;
                        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                    }
                }
            }
        }
    }
}
