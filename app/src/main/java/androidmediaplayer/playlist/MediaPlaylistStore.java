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
    private static final int LIST_MAGIC = 0x414d4c31;
    private static final int HEAD_MAGIC = 0x414d4831;
    private static final int MAX_RECORD = 8 * 1024 * 1024;
    private static final int MAX_ITEMS = 4096;
    private final File mediaDir;
    private final File playlistDir;
    private final long maxUploadBytes;
    private final long quotaBytes;

    public static final class MediaRecord {
        public final String mediaId;
        public final String displayName;
        public final PlaylistPolicy.Media media;
        public final long sizeBytes;
        public final String sha256;

        private MediaRecord(String mediaId, String displayName, PlaylistPolicy.Media media, long sizeBytes, String sha256) {
            this.mediaId = mediaId;
            this.displayName = displayName;
            this.media = media;
            this.sizeBytes = sizeBytes;
            this.sha256 = sha256;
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
        public final PlaylistPolicy.Mode mode;
        public final Map<String, String> customNext;

        private Snapshot(long version, List<Item> items, PlaylistPolicy.Mode mode,
                         Map<String, String> customNext) {
            this.playlistVersion = version;
            this.items = Collections.unmodifiableList(new ArrayList<>(items));
            this.mode = mode;
            this.customNext = Collections.unmodifiableMap(new LinkedHashMap<>(customNext));
        }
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
        public enum Reason { TOO_LARGE, QUOTA, LENGTH_MISMATCH, EMPTY }
        public final Reason reason;
        private UploadException(Reason reason) {
            super(reason.name());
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
        synchronized (UPLOAD_LOCK) {
            synchronized (LOCK) {
                ensureDir(mediaDir);
                ensureDir(playlistDir);
                cleanupStages(mediaDir);
                cleanupStages(playlistDir);
                if (!headFile().exists() && revisionFiles().isEmpty()) writeHead(0);
            }
        }
    }

    /** expectedSize: exact number of media bytes, or -1 if unknown. Caller owns the input stream. */
    public MediaRecord importMedia(InputStream input, long expectedSize, String displayName,
                                   PlaylistPolicy.Media media) throws IOException {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(media, "media");
        requireDisplayName(displayName);
        if (expectedSize < -1) throw new IllegalArgumentException("Invalid expected size");
        if (expectedSize == 0) throw new UploadException(UploadException.Reason.EMPTY);
        if (expectedSize > maxUploadBytes) throw new UploadException(UploadException.Reason.TOO_LARGE);
        synchronized (UPLOAD_LOCK) {
            long used = mediaBytes();
            long available = quotaBytes - used;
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
                        if (maxUploadBytes - count < len) throw new UploadException(UploadException.Reason.TOO_LARGE);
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
                MediaRecord record = new MediaRecord(id, displayName, media, count, hex(hash.digest()));
                writeFrame(new File(stage, "record"), encodeMedia(record));
                publish(stage, committed);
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
            return Collections.unmodifiableList(records);
        }
    }

    /** Internal playback adapter only: never send this local file path over HTTP. */
    public File resolveMediaFile(String mediaId) throws IOException {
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
            readMedia(mediaId);
            return canonicalPayload;
        }
    }

    public InputStream openMedia(String mediaId) throws IOException {
        return new FileInputStream(resolveMediaFile(mediaId));
    }

    public Snapshot readPlaylist() throws IOException {
        synchronized (LOCK) {
            return loadPlaylist();
        }
    }

    public Snapshot savePlaylist(long expectedVersion, List<Item> items, PlaylistPolicy.Mode mode,
                                 Map<String, String> customNext) throws IOException {
        synchronized (LOCK) {
            Snapshot current = loadPlaylist();
            if (current.playlistVersion != expectedVersion) {
                throw new VersionConflictException(current.playlistVersion);
            }
            NavigableMap<Long, File> revisions = revisionFiles();
            long highWater = revisions.isEmpty() ? expectedVersion : Math.max(expectedVersion, revisions.firstKey());
            if (highWater == Long.MAX_VALUE) throw new IOException("Playlist version exhausted");
            Snapshot next = new Snapshot(highWater + 1, items, Objects.requireNonNull(mode, "mode"),
                                         customNext);
            buildPolicy(next);
            File stage = new File(playlistDir, STAGE_PREFIX + UUID.randomUUID());
            try {
                writeFrame(stage, encodePlaylist(next));
                publish(stage, new File(playlistDir, fileName(next.playlistVersion)));
                writeHead(next.playlistVersion);
            } catch (IOException | RuntimeException failure) {
                cleanupAfterFailure(stage, failure);
                throw failure;
            }
            return next;
        }
    }

    public PlaylistPolicy.Config toPolicyConfig(Snapshot snapshot) throws IOException {
        synchronized (LOCK) {
            return buildPolicy(Objects.requireNonNull(snapshot, "snapshot"));
        }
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
            default: throw new AssertionError(mode);
        }
    }

    public static PlaylistPolicy.Mode parseMode(String mode) {
        if ("list".equals(mode)) return PlaylistPolicy.Mode.LIST;
        if ("single".equals(mode)) return PlaylistPolicy.Mode.SINGLE;
        if ("returnFirst".equals(mode)) return PlaylistPolicy.Mode.RETURN_FIRST;
        if ("custom".equals(mode)) return PlaylistPolicy.Mode.CUSTOM;
        throw new IllegalArgumentException("Invalid mode");
    }

    private PlaylistPolicy.Config buildPolicy(Snapshot snapshot) throws IOException {
        if (snapshot.items.size() > MAX_ITEMS || snapshot.customNext.size() > MAX_ITEMS) {
            throw new IllegalArgumentException("Playlist entry limit exceeded");
        }
        Map<String, PlaylistPolicy.Media> types = new HashMap<>();
        List<PlaylistPolicy.Entry> entries = new ArrayList<>();
        for (Item item : snapshot.items) {
            PlaylistPolicy.Media type = types.get(item.mediaId);
            if (type == null) {
                type = readMedia(item.mediaId).media;
                types.put(item.mediaId, type);
            }
            entries.add(new PlaylistPolicy.Entry(item.entryId, type));
        }
        return new PlaylistPolicy.Config(entries, snapshot.mode, snapshot.customNext);
    }

    private NavigableMap<Long, File> revisionFiles() throws IOException {
        NavigableMap<Long, File> versions = new TreeMap<>(Collections.reverseOrder());
        for (File f : files(playlistDir)) {
            String name = f.getName();
            if (!name.startsWith(LIST_PREFIX)) continue;
            try {
                long version = Long.parseLong(name.substring(LIST_PREFIX.length()));
                if (version > 0 && name.equals(fileName(version))) versions.put(version, f);
            } catch (NumberFormatException ignored) {}
        }
        return versions;
    }

    private File headFile() { return new File(playlistDir, "head"); }

    private void writeHead(long version) throws IOException {
        File stage = new File(playlistDir, STAGE_PREFIX + UUID.randomUUID());
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeInt(HEAD_MAGIC);
                out.writeLong(version);
            }
            writeFrame(stage, bytes.toByteArray());
            // Android/Linux internal filesystems use same-directory rename to replace the existing file.
            // Never delete the previous head first; failure leaves it unchanged.
            if (!stage.renameTo(headFile())) throw new IOException("Cannot advance playlist head");
        } catch (IOException | RuntimeException failure) {
            cleanupAfterFailure(stage, failure);
            throw failure;
        }
    }

    private Snapshot loadPlaylist() throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(readFrame(headFile())))) {
            if (in.readInt() != HEAD_MAGIC) throw new IOException("Invalid playlist head");
            long version = in.readLong();
            if (version < 0 || in.read() != -1) throw new IOException("Invalid playlist head version");
            if (version == 0) return new Snapshot(0, Collections.emptyList(), PlaylistPolicy.Mode.LIST,
                                                   Collections.emptyMap());
            Snapshot parsed = decodePlaylist(new File(playlistDir, fileName(version)), version);
            buildPolicy(parsed);
            return parsed;
        } catch (IOException | IllegalArgumentException | NullPointerException corrupt) {
            throw new StoreUnavailableException("Committed playlist revision unavailable; files retained for recovery", corrupt);
        }
    }

    private static byte[] encodePlaylist(Snapshot snapshot) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(LIST_MAGIC);
            out.writeLong(snapshot.playlistVersion);
            out.writeUTF(modeName(snapshot.mode));
            out.writeInt(snapshot.items.size());
            for (Item item : snapshot.items) {
                out.writeUTF(item.entryId);
                out.writeUTF(item.mediaId);
            }
            out.writeInt(snapshot.customNext.size());
            for (Map.Entry<String, String> jump : snapshot.customNext.entrySet()) {
                out.writeUTF(jump.getKey());
                out.writeUTF(jump.getValue());
            }
        }
        return bytes.toByteArray();
    }

    private static Snapshot decodePlaylist(File file, long version) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(readFrame(file)))) {
            if (in.readInt() != LIST_MAGIC || in.readLong() != version) throw new IOException("Wrong playlist version/magic");
            PlaylistPolicy.Mode mode = parseMode(in.readUTF());
            int count = boundedCount(in.readInt());
            List<Item> items = new ArrayList<>();
            for (int i = 0; i < count; i++) items.add(new Item(in.readUTF(), in.readUTF()));
            int links = boundedCount(in.readInt());
            Map<String, String> jumps = new LinkedHashMap<>();
            for (int i = 0; i < links; i++) {
                if (jumps.put(in.readUTF(), in.readUTF()) != null) throw new IOException("Duplicate jump key");
            }
            if (in.read() != -1) throw new IOException("Unexpected playlist bytes");
            return new Snapshot(version, items, mode, jumps);
        }
    }

    private static int boundedCount(int count) throws IOException {
        if (count < 0 || count > MAX_ITEMS) throw new IOException("Invalid item count");
        return count;
    }

    private static byte[] encodeMedia(MediaRecord record) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(MEDIA_MAGIC);
            out.writeUTF(record.mediaId);
            out.writeUTF(record.displayName);
            out.writeUTF(record.media.name());
            out.writeLong(record.sizeBytes);
            out.writeUTF(record.sha256);
        }
        return bytes.toByteArray();
    }

    private MediaRecord readMedia(String id) throws IOException {
        File dir = directoryFor(id);
        File payload = new File(dir, "payload");
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(readFrame(new File(dir, "record"))))) {
            if (in.readInt() != MEDIA_MAGIC || !id.equals(in.readUTF())) throw new IOException("Invalid media identity");
            String name = in.readUTF();
            requireDisplayName(name);
            PlaylistPolicy.Media media = PlaylistPolicy.Media.valueOf(in.readUTF());
            long size = in.readLong();
            String hash = in.readUTF();
            if (size <= 0 || !payload.isFile() || payload.length() != size
                    || !hash.matches("[a-f0-9]{64}") || in.read() != -1) {
                throw new IOException("Invalid or incomplete media record");
            }
            return new MediaRecord(id, name, media, size, hash);
        } catch (IllegalArgumentException corrupt) {
            throw new IOException("Invalid media record", corrupt);
        }
    }

    private long mediaBytes() throws IOException {
        long total = 0;
        for (File dir : files(mediaDir)) {
            if (!dir.getName().startsWith(MEDIA_PREFIX)) continue;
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

    private static void cleanupStages(File parent) throws IOException {
        for (File candidate : files(parent)) {
            if (candidate.getName().startsWith(STAGE_PREFIX)) deleteStage(candidate);
        }
    }

    private static void deleteStage(File stage) throws IOException {
        if (stage.isDirectory()) {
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
}
