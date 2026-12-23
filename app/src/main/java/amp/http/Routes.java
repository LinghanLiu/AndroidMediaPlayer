package amp.http;

import androidmediaplayer.playlist.DevicePlayerSettingsStore;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.*;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.function.Predicate;
import java.util.function.LongSupplier;

public final class Routes {
    public static final String BASE = "/api/v1";
    private static final String COOKIE = "AMP_WEB_SESSION";
    private static final Set<String> ACTIONS = set("play","pause","resume","stop","next","previous","seek","volume","mode","blank","unblank");
    private static final Set<String> MODES = set("list","single","returnFirst","custom","onDemand");
    private static final Set<String> DISPLAY_MODES = set("source","window");
    private static final int IMAGE_DURATION_MIN_MS = 250, IMAGE_DURATION_MAX_MS = 600_000, IMAGE_DURATION_DEFAULT_MS = 5_000;
    private static final int JSON_LIMIT = 256 * 1024, MAX_ITEMS = 10000;
    private final Ports ports;
    private final Config cfg;
    private final Semaphore uploads;
    private long lastPreviewRequest;
    private boolean previewRequested;
    private final Semaphore loginWorker = new Semaphore(1);
    private final SecureRandom random = new SecureRandom();
    private static final long MAX_ACTIVE_SESSION_MS = 8L * 60 * 60 * 1000;
    private final Map<String, Session> sessions = new LinkedHashMap<>();
    private final LongSupplier sessionClock;
    private static final class Session {
        final long absoluteDeadline;
        long idleDeadline;
        Session(long now, long idleMs) {
            absoluteDeadline = now + Math.max(idleMs, MAX_ACTIVE_SESSION_MS);
            idleDeadline = now + idleMs;
        }
    }

    public Routes(Ports ports, Config cfg) {
        this(ports, cfg, Routes::millis);
    }

    Routes(Ports ports, Config cfg, LongSupplier sessionClock) {
        this.sessionClock = Objects.requireNonNull(sessionClock);
        this.ports = Objects.requireNonNull(ports);
        this.cfg = Objects.requireNonNull(cfg);
        uploads = new Semaphore(cfg.concurrentUploads);
    }

    /** Store owns atomic compare-and-set and quotas. Player owns ordering and snapshots. */
    public interface Ports {
        State state() throws Failure;
        List<Media> media() throws Failure;
        /** Read until EOF BEFORE publishing. Any thrown exception must abort provisional storage. */
        Media upload(String filename, long length, InputStream body) throws IOException, Failure;
        Playlist playlist() throws Failure;
        Playlist replacePlaylist(long expectedRevision, List<Entry> entries) throws Failure;
        PlayerSettings playerSettings() throws Failure;
        PlayerSettings replacePlayerSettings(long expectedRevision, String repeatMode, Map<String,String> customNext,
                                             Integer imageDurationMs, String displayMode, Integer transitionDurationMs) throws Failure;
        Storage storage() throws Failure;
        void deleteMedia(String id) throws Failure;
        /** Capture trigger, not a synchronous wait. Actual media generation is owned by the player. */
        default void requestPreview() throws Failure {}
        default PreviewFrame previewFrame() throws Failure { return null; }
        long submit(Command command) throws Failure;
        JsonObject commandResult(long commandId) throws Failure;
        /** Map only known bundle resources; do not treat path as a disk path. */
        default Response asset(String path) { return null; }
    }

    public static final class Config {
        public final Set<String> origins;
        public final Predicate<String> permittedPeer;
        private final PasswordAccount account;
        private final String cleartextTestPeer;
        public final long maxUploadBytes, sessionTtlMs;
        public final int concurrentUploads;
        /** Normal configuration permits HTTPS only. */
        public Config(Set<String> origins, Predicate<String> permittedPeer, PasswordAccount account,
                      long maxUploadBytes, int concurrentUploads, long sessionTtlMs) {
            this(origins,permittedPeer,account,maxUploadBytes,concurrentUploads,sessionTtlMs,null);
        }
        /** For an isolated one-peer fixture using disposable credentials only. Never configure this for real users. */
        public Config(Set<String> origins, Predicate<String> permittedPeer, PasswordAccount account,
                      long maxUploadBytes, int concurrentUploads, long sessionTtlMs, String cleartextTestPeer) {
            if(origins.isEmpty() || maxUploadBytes <= 0 || concurrentUploads < 1 ||
                    sessionTtlMs < 1000 || sessionTtlMs > 86400000L)
                throw new IllegalArgumentException("explicit LAN origins, account and bounded limits required");
            if(cleartextTestPeer!=null && !cleartextTestPeer.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}|[a-fA-F0-9]*:[a-fA-F0-9:]+"))
                throw new IllegalArgumentException("plaintext fixture requires one exact peer IP");
            int http=0;
            for(String origin : origins) {
                if(!origin.matches("https?://(\\[[0-9a-fA-F:]+\\]|[A-Za-z0-9.-]+)(:[0-9]{1,5})?"))
                    throw new IllegalArgumentException("invalid origin");
                if(origin.startsWith("http://"))http++;
            }
            if(http>0 && (cleartextTestPeer==null || origins.size()!=1))
                throw new IllegalArgumentException("plaintext allowed only for one explicitly configured test origin and peer");
            if(http==0 && cleartextTestPeer!=null)
                throw new IllegalArgumentException("plaintext fixture requires a matching HTTP origin");
            this.origins = Collections.unmodifiableSet(new HashSet<>(origins));
            this.permittedPeer = Objects.requireNonNull(permittedPeer);
            this.account = Objects.requireNonNull(account,"account must be provisioned on the box");
            if(account.isLocalFactory()){
                String origin=origins.iterator().next();
                if(origins.size()!=1 || !"127.0.0.1".equals(cleartextTestPeer) ||
                        !origin.matches("http://127\\.0\\.0\\.1:[1-9][0-9]{0,4}") ||
                        Integer.parseInt(origin.substring(origin.lastIndexOf(':')+1))>65535)
                    throw new IllegalArgumentException("Factory login is only available on an explicitly opened 127.0.0.1 origin.");
            }
            this.cleartextTestPeer=cleartextTestPeer;
            this.maxUploadBytes=maxUploadBytes;this.concurrentUploads=concurrentUploads;this.sessionTtlMs=sessionTtlMs;
        }
    }
    boolean requiresFactoryLoopback(){return cfg.account.isLocalFactory();}
    boolean supportsScheme(String scheme){
        return "https".equals(scheme) ? cfg.cleartextTestPeer==null : "http".equals(scheme) && cfg.cleartextTestPeer!=null;
    }
    public static final class Request {
        public final String method, path, query, peer, scheme;
        public final long contentLength;
        public final InputStream body;
        private final Map<String,String> headers = new HashMap<>();
        /** Peer and scheme come from actual connection; never forwarded request headers. -1 = unknown length. */
        public Request(String method, String path, String query, String peer, String scheme,
                       Map<String,String> headers, long contentLength, InputStream body) {
            this.method=method; this.path=path; this.query=query; this.peer=peer; this.scheme=scheme;
            this.body=body; this.contentLength=contentLength;
            for (Map.Entry<String,String> h : headers.entrySet()) this.headers.put(h.getKey().toLowerCase(Locale.ROOT), h.getValue());
        }
        public String header(String name) { return headers.get(name.toLowerCase(Locale.ROOT)); }
    }
    public static final class Response {
        public final int status;
        public final byte[] body;
        public final Map<String,String> headers = new LinkedHashMap<>();
        public Response(int status, String type, byte[] body) {
            this.status=status; this.body=body;
            if (type != null) headers.put("Content-Type", type);
            headers.put("Cache-Control", "no-store");
            headers.put("X-Content-Type-Options", "nosniff");
            headers.put("Referrer-Policy", "no-referrer");
            headers.put("X-Frame-Options", "DENY");
        }
    }
    public static final class Failure extends Exception {
        public final int status;
        public final String code;
        public Failure(int status, String code, String details) { super(details); this.status=status; this.code=code; }
    }
    public static final class State {
        public final String status, entryId, mode, repeatMode, mediaKind;
        public final long positionMs, durationMs, stateSeq, playlistRevision;
        public final int volume;
        public final boolean blank;
        public State(String status, String entryId, long positionMs, long durationMs, int volume,
                     String mode, long stateSeq, long playlistRevision, boolean blank) {
            this(status,entryId,positionMs,durationMs,volume,mode,stateSeq,playlistRevision,blank,null);
        }
        public State(String status, String entryId, long positionMs, long durationMs, int volume,
                     String mode, long stateSeq, long playlistRevision, boolean blank, String mediaKind) {
            this.mediaKind=checkedMediaKind(mediaKind);
            this.status=status; this.entryId=entryId; this.mode=mode; this.repeatMode=mode; this.positionMs=positionMs;
            this.durationMs=durationMs; this.volume=volume; this.stateSeq=stateSeq;
            this.playlistRevision=playlistRevision; this.blank=blank;
        }
    }
    public static final class Entry {
        public final String entryId, mediaId, name, mediaKind;
        public Entry(String entryId, String mediaId, String name) {this(entryId,mediaId,name,null);}
        public Entry(String entryId, String mediaId, String name, String mediaKind) {
            this.entryId=entryId;this.mediaId=mediaId;this.name=name;this.mediaKind=checkedMediaKind(mediaKind);
        }
    }
    public static final class Media {
        public final String id, name, mediaKind;
        public final long size;
        // Verifies full wire consumption without advertising it as managed disk usage.
        private final transient long receivedUploadBytes;
        public Media(String id, String name, long size) {this(id,name,size,null);}
        public Media(String id, String name, long size, String mediaKind) {this(id,name,size,mediaKind,size);}
        Media(String id, String name, long size, String mediaKind, long receivedUploadBytes) {
            this.id=id;this.name=name;this.size=size;this.mediaKind=checkedMediaKind(mediaKind);
            this.receivedUploadBytes=receivedUploadBytes;
        }
    }
    public static final class Playlist {
        public final long revision;
        public final List<Entry> items;
        public Playlist(long revision, List<Entry> items) {
            this.revision=revision; this.items=Collections.unmodifiableList(new ArrayList<>(items));
        }
    }
    public static final class PlayerSettings {
        public final long revision;
        public final String repeatMode, displayMode;
        public final Map<String,String> customNext;
        public final int imageDurationMs,transitionDurationMs;
        public PlayerSettings(long revision,String repeatMode,Map<String,String> customNext) {
            this(revision,repeatMode,customNext,IMAGE_DURATION_DEFAULT_MS);
        }
        public PlayerSettings(long revision,String repeatMode,Map<String,String> customNext,int imageDurationMs) {
            this(revision,repeatMode,customNext,imageDurationMs,"source");
        }
        public PlayerSettings(long revision,String repeatMode,Map<String,String> customNext,int imageDurationMs,String displayMode) {
            this(revision,repeatMode,customNext,imageDurationMs,displayMode,DevicePlayerSettingsStore.DEFAULT_TRANSITION_DURATION_MS);
        }
        public PlayerSettings(long revision,String repeatMode,Map<String,String> customNext,int imageDurationMs,String displayMode,int transitionDurationMs) {
            if(!DevicePlayerSettingsStore.validTransitionDuration(transitionDurationMs)) throw new IllegalArgumentException("invalid transition duration");
            this.transitionDurationMs=transitionDurationMs;
            if(imageDurationMs<IMAGE_DURATION_MIN_MS || imageDurationMs>IMAGE_DURATION_MAX_MS)
                throw new IllegalArgumentException("invalid image duration");
            if(!DISPLAY_MODES.contains(displayMode)) throw new IllegalArgumentException("invalid display mode");
            this.revision=revision;this.repeatMode=repeatMode;this.imageDurationMs=imageDurationMs;this.displayMode=displayMode;
            this.customNext=Collections.unmodifiableMap(new LinkedHashMap<>(customNext));
        }
    }
    public static final class Storage {
        public final long availableBytes,totalBytes,mediaUsedBytes,mediaQuotaBytes;
        public Storage(long availableBytes,long totalBytes,long mediaUsedBytes,long mediaQuotaBytes) {
            if(availableBytes<0 || totalBytes<0 || availableBytes>totalBytes || mediaUsedBytes<0 || mediaQuotaBytes<=0)
                throw new IllegalArgumentException("invalid volume or managed storage capacity");
            this.availableBytes=availableBytes;this.totalBytes=totalBytes;
            this.mediaUsedBytes=mediaUsedBytes;this.mediaQuotaBytes=mediaQuotaBytes;
        }
    }
    public static final class PreviewFrame {
        public final long capturedAtNs;
        public final int width,height;
        private final byte[] jpeg;
        public final String mediaKind;
        /** Timestamp the actual sample with System.nanoTime, not HTTP response time. */
        public PreviewFrame(byte[] jpeg,long capturedAtNs,int width,int height) {
            this(jpeg,capturedAtNs,width,height,null);
        }
        public PreviewFrame(byte[] jpeg,long capturedAtNs,int width,int height,String mediaKind) {
            if(mediaKind!=null && !"video".equals(mediaKind) && !"image".equals(mediaKind))
                throw new IllegalArgumentException("a preview source is actual video or image");
            if(jpeg==null || jpeg.length<4 || jpeg.length>1024*1024 ||
                    width<=0 || height<=0 || width>4096 || height>4096 ||
                    (jpeg[0]&255)!=255 || (jpeg[1]&255)!=216 ||
                    (jpeg[jpeg.length-2]&255)!=255 || (jpeg[jpeg.length-1]&255)!=217)
                throw new IllegalArgumentException("preview must be bounded JPEG data");
            this.jpeg=jpeg.clone();this.capturedAtNs=capturedAtNs;this.width=width;this.height=height;this.mediaKind=mediaKind;
        }
    }
    private static String checkedMediaKind(String kind){
        if(kind!=null && !"video".equals(kind) && !"image".equals(kind) && !"audio".equals(kind))
            throw new IllegalArgumentException("unknown media kind");
        return kind;
    }
    public static final class Command {
        public final String action, entryId, mode;
        public final Long positionMs, playlistRevision;
        public final Integer volume;
        private Command(String action, String entryId, Long positionMs, Integer volume, String mode, Long playlistRevision) {
            this.action=action; this.entryId=entryId; this.positionMs=positionMs; this.volume=volume; this.mode=mode;
            this.playlistRevision=playlistRevision;
        }
    }
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();

    public Response handle(Request req) {
        try { return route(req); }
        catch (Failure e) {
            Response r = error(e.status,e.code,e.getMessage());
            return r;
        }
        catch (UploadLimit e) { return error(413,"upload_too_large","Upload exceeds the body limit."); }
        catch (IOException e) { return error(400,"invalid_body","The request stream was incomplete or invalid."); }
        catch (RuntimeException e) { return error(500,"internal_error","Unable to complete the request."); }
    }

    private Response route(Request r) throws Failure, IOException {
        String origin = r.scheme + "://" + r.header("Host");
        if(!supportsScheme(r.scheme) || ("http".equals(r.scheme) && !cfg.cleartextTestPeer.equals(r.peer)))
            throw fail(403,"transport_denied","Management credentials require HTTPS.");
        if (!cfg.permittedPeer.test(r.peer) || !cfg.origins.contains(origin)) throw fail(403,"lan_denied","Management access denied.");
        String browserOrigin = r.header("Origin");
        if (browserOrigin != null && !origin.equals(browserOrigin)) throw fail(403,"origin_denied","Request must be same origin.");
        String fetch = r.header("Sec-Fetch-Site");
        if ("cross-site".equals(fetch) && (r.path.startsWith(BASE) || !"GET".equals(r.method)))
            throw fail(403,"origin_denied","Request must be same origin.");
        if (!r.path.startsWith(BASE + "/")) {
            if ("GET".equals(r.method) && ("/".equals(r.path) || "/playlist".equals(r.path) || "/library".equals(r.path)
                    || r.path.matches("/assets/[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*")
                    && !Arrays.asList(r.path.split("/")).contains(".."))) {
                Response page = ports.asset("/library".equals(r.path) ? "/playlist" : r.path);
                if (page != null) {
                    page.headers.put("Content-Security-Policy","default-src 'self'; connect-src 'self'; img-src 'self' blob:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'");
                    return page;
                }
            }
            throw fail(404,"not_found","Route not found.");
        }
        if ((BASE + "/session").equals(r.path)) return session(r, origin);
        final String id = cookie(r);
        if (!validSession(id)) throw signInRequired();
        if (!"GET".equals(r.method) && !origin.equals(browserOrigin))
            throw fail(403,"origin_required","Browser mutations require a same-origin request.");
        String resource=r.path.substring(BASE.length());
        if ("/session/activity".equals(resource)) {
            if (!"POST".equals(r.method)) return method("POST");
            if (r.query != null || r.contentLength > 0 || r.header("Transfer-Encoding") != null)
                throw bad("This request takes no data.");
            // A deliberate foreground action, not a timer-based read, can extend the idle limit.
            if (!renewSession(id)) throw signInRequired();
            return new Response(204,null,new byte[0]);
        }
        Response response = playerRequest(r,resource);
        if (!"GET".equals(r.method) && response.status >= 200 && response.status < 300)
            renewSession(id);  // Successful control only; a long request never revives a signed-out session.
        return response;
    }

    private Response playerRequest(Request r, String resource) throws Failure, IOException {
        if(resource.startsWith("/media/") && !"/media/uploads".equals(resource)) {
            String mediaId=resource.substring("/media/".length());
            if(!mediaId.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
                throw fail(404,"not_found","Media resource not found.");
            if(!"DELETE".equals(r.method)) return method("DELETE");
            ports.deleteMedia(mediaId);
            return new Response(204,null,new byte[0]);
        }
        switch (resource) {
            case "/player-settings":
                if("GET".equals(r.method)) return playerSettingsResponse(ports.playerSettings());
                if("PUT".equals(r.method)) return playerSettingsPut(r);
                return method("GET, PUT");
            case "/storage":
                if(!"GET".equals(r.method)) return method("GET");
                return json(200,ports.storage());
            case "/preview.jpg":
                if(!"GET".equals(r.method)) return method("GET");
                return preview();
            case "/state":
                if (!"GET".equals(r.method)) return method("GET");
                return json(200, ports.state());
            case "/media":
                if (!"GET".equals(r.method)) return method("GET");
                return json(200, Collections.singletonMap("items",ports.media()));
            case "/media/uploads":
                if (!"POST".equals(r.method)) return method("POST");
                return upload(r);
            case "/playlist":
                if ("GET".equals(r.method)) {
                    Playlist p=ports.playlist();
                    if (p==null) throw fail(503,"store_unavailable","Playlist is unavailable.");
                    return playlistResponse(p);
                }
                if ("PUT".equals(r.method)) return playlistPut(r);
                return method("GET, PUT");
            case "/playback":
                if ("GET".equals(r.method)) {
                    if (r.query == null || !r.query.matches("commandId=[0-9]{1,19}")) throw bad("Expected commandId.");
                    long id=decimal(r.query.substring(10));
                    JsonObject result=ports.commandResult(id);
                    if (result==null) throw fail(404,"command_not_found","Command is unknown or expired.");
                    return json(200,result);
                }
                if (!"POST".equals(r.method)) return method("GET, POST");
                long commandId=ports.submit(command(readObject(r)));
                Map<String,Object> reply=new LinkedHashMap<>(); reply.put("accepted",true); reply.put("commandId",commandId);
                return json(202,reply);
            default: throw fail(404,"not_found","Route not found.");
        }
    }

    private Response session(Request r, String origin) throws Failure, IOException {
        if (!"POST".equals(r.method) && !"DELETE".equals(r.method)) return method("POST, DELETE");
        if (!origin.equals(r.header("Origin"))) throw fail(403,"origin_required","Sign-in and sign-out require a same-origin request.");
        String suffix="; Path=/api/v1; HttpOnly; SameSite=Strict" + ("https".equals(r.scheme) ? "; Secure" : "");
        if ("DELETE".equals(r.method)) {
            synchronized(this) { sessions.remove(cookie(r)); }
            Response response=new Response(204,null,new byte[0]);
            response.headers.put("Set-Cookie",COOKIE+"=; Max-Age=0"+suffix); return response;
        }
        JsonObject credentials=readObject(r,4096);
        if(credentials.size()!=2 || !credentials.has("username") || !credentials.has("password"))
            throw bad("Expected username and password.");
        String username=credential(credentials,"username",64);
        char[] password=credential(credentials,"password",128).toCharArray();
        String id;
        try {
            // Run one costly derivation at a time without holding the session lock.
            if(!loginWorker.tryAcquire())throw fail(503,"auth_busy","Sign-in is temporarily busy.");
            try {
                boolean valid;
                try{valid=cfg.account.verify(username,password);}
                catch(GeneralSecurityException e){throw fail(503,"auth_unavailable","Sign-in is temporarily unavailable.");}
                synchronized(this) {
                    long now=sessionClock.getAsLong();
                    if(!valid)throw fail(401,"invalid_credentials","Username or password is incorrect.");
                    purge(now);
                    sessions.remove(cookie(r));
                    if(sessions.size()>=32)throw fail(503,"session_capacity","Too many active browser sessions.");
                    byte[] bytes=new byte[32]; random.nextBytes(bytes);
                    StringBuilder hex=new StringBuilder(64);
                    for(byte b:bytes){hex.append(Character.forDigit((b >> 4)&15,16));hex.append(Character.forDigit(b&15,16));}
                    id=hex.toString(); sessions.put(id,new Session(now,cfg.sessionTtlMs));
                }
            } finally { loginWorker.release(); }
        } finally { Arrays.fill(password,'\0'); }
        Response response=json(200,Collections.singletonMap("authenticated",true));
        // Cookie lifetime tracks the hard bound, while the server independently rejects idle sessions.
        // Renewals never replace the cookie (no response-order race with logout or another sign-in).
        response.headers.put("Set-Cookie",COOKIE+"="+id+"; Max-Age="+(Math.max(cfg.sessionTtlMs,MAX_ACTIVE_SESSION_MS)/1000)+suffix);
        return response;
    }
    private static String credential(JsonObject o,String key,int max) throws Failure {
        JsonElement e=o.get(key);
        if(e==null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString())
            throw bad("Expected username and password strings.");
        String value=e.getAsString();
        // Empty/oversize values are uniform invalid credentials, not passwords echoed in an error.
        return value.length()>max ? "" : value;
    }
    private static Failure signInRequired() {
        return fail(401,"unauthorized","Sign in to the management console.");
    }
    private synchronized boolean validSession(String id) {
        purge(sessionClock.getAsLong());
        return id!=null && sessions.containsKey(id);
    }
    private synchronized boolean renewSession(String id) {
        long now=sessionClock.getAsLong();
        purge(now);
        Session session=id==null ? null : sessions.get(id);
        if (session==null) return false;
        session.idleDeadline = Math.min(session.absoluteDeadline, now + cfg.sessionTtlMs);
        return true;
    }
    private void purge(long now) {
        Iterator<Session> expires=sessions.values().iterator();
        while(expires.hasNext()) {
            Session session=expires.next();
            if(session.idleDeadline<=now || session.absoluteDeadline<=now) expires.remove();
        }
    }
    private static String cookie(Request r) {
        String all=r.header("Cookie");
        if (all!=null && all.length()<=4096) for(String p:all.split(";")) {
            String v=p.trim();
            if(v.startsWith(COOKIE+"=")) {
                v=v.substring(COOKIE.length()+1); return v.matches("[0-9a-f]{64}") ? v : null;
            }
        }
        return null;
    }

    private Response upload(Request r) throws Failure, IOException {
        requireType(r,"application/octet-stream");
        if (r.contentLength<0) throw fail(411,"length_required","A file length is required.");
        if (r.contentLength==0) throw bad("Empty upload.");
        if (r.contentLength>cfg.maxUploadBytes) throw new UploadLimit();
        String encoded=r.header("X-Filename");
        if (encoded==null || encoded.length()>1024) throw bad("X-Filename is required.");
        String filename;
        try { filename=URLDecoder.decode(encoded.replace("+","%2B"),"UTF-8"); }
        catch (IllegalArgumentException e) { throw bad("Malformed X-Filename."); }
        if (filename.trim().isEmpty() || filename.length()>255 || ".".equals(filename) || "..".equals(filename)
                || filename.indexOf('/')>=0 || filename.indexOf('\\')>=0 || filename.indexOf('\uFFFD')>=0
                || filename.matches("(?s).*\\p{Cntrl}.*")) throw bad("Invalid media filename.");
        if (!uploads.tryAcquire()) throw fail(429,"upload_busy","Too many simultaneous uploads.");
        try {
            ExactInput body=new ExactInput(r.body,r.contentLength);
            Media item=ports.upload(filename,r.contentLength,body);
            if (!body.complete || item==null || item.receivedUploadBytes!=r.contentLength ||
                    item.size<=0 || item.size>r.contentLength ||
                    (item.size!=r.contentLength && !"image".equals(item.mediaKind)))
                throw fail(500,"upload_incomplete","The media store did not complete the upload.");
            return json(201,item);
        } finally { uploads.release(); }
    }
    static final class UploadLimit extends IOException {}
    private static final class ExactInput extends InputStream {
        final InputStream delegate;
        long remaining;
        boolean complete;
        ExactInput(InputStream delegate,long remaining) { this.delegate=delegate; this.remaining=remaining; }
        @Override public int read() throws IOException {
            if (complete) return -1;
            if (remaining==0) {
                if (delegate.read()!=-1) throw new UploadLimit();
                complete=true; return -1;
            }
            int v=delegate.read();
            if(v<0) throw new EOFException("Truncated upload");
            remaining--; return v;
        }
        @Override public int read(byte[] b,int o,int n) throws IOException {
            if (b==null) throw new NullPointerException();
            if (o<0 || n<0 || o>b.length-n) throw new IndexOutOfBoundsException();
            if (n==0) return 0;
            if (remaining==0) return read();
            int count=delegate.read(b,o,(int)Math.min(remaining,n));
            if(count<0) throw new EOFException("Truncated upload");
            remaining-=count; return count;
        }
    }

    private Response playlistPut(Request r) throws Failure, IOException {
        long revision=match(r,"playlist");
        JsonObject input=readObject(r);
        if(input.size()!=1 || !input.has("items"))
            throw bad("Playlist accepts items only. Repeat policy is updated under player-settings.");
        JsonElement items=input.get("items");
        if(!items.isJsonArray() || items.getAsJsonArray().size()>MAX_ITEMS) throw bad("Invalid playlist.");
        List<Entry> entries=new ArrayList<>();
        Set<String> ids=new HashSet<>();
        for(JsonElement e:items.getAsJsonArray()) {
            if(!e.isJsonObject()) throw bad("Invalid playlist entry.");
            JsonObject item=e.getAsJsonObject();
            String id=id(item,"entryId"),media=id(item,"mediaId");
            if(!ids.add(id)) throw bad("Duplicate entry ID.");
            entries.add(new Entry(id,media,null));
        }
        return playlistResponse(ports.replacePlaylist(revision,entries));
    }
    private Response playerSettingsPut(Request r) throws Failure, IOException {
        long revision=match(r,"player settings");
        JsonObject input=readObject(r);
        boolean durationProvided=input.has("imageDurationMs"), displayProvided=input.has("displayMode"), transitionProvided=input.has("transitionDurationMs");
        if(input.size()!=(2+(durationProvided?1:0)+(displayProvided?1:0)+(transitionProvided?1:0))
                || !input.has("repeatMode") || !input.has("customNext"))
            throw bad("Player settings require repeatMode and customNext; imageDurationMs, displayMode and transitionDurationMs are optional.");
        String display=null;
        if(displayProvided) {
            display=string(input,"displayMode",8);
            if(!DISPLAY_MODES.contains(display))throw bad("displayMode must be source or window.");
        }
        Integer duration=null;
        if(durationProvided){
            long ms=integer(input,"imageDurationMs");
            if(ms<IMAGE_DURATION_MIN_MS || ms>IMAGE_DURATION_MAX_MS)
                throw bad("imageDurationMs must be an integer from 250 to 600000.");
            duration=(int)ms;
        }
        Integer transition=null;
        if(transitionProvided) {
            long ms=integer(input,"transitionDurationMs");
            if(!DevicePlayerSettingsStore.validTransitionDuration(ms))
                throw bad("transitionDurationMs must be 0, 400, or 1000.");
            transition=(int)ms;
        }
        String mode=mode(input,"repeatMode");
        JsonElement custom=input.get("customNext");
        if(!custom.isJsonObject() || custom.getAsJsonObject().size()>MAX_ITEMS) throw bad("Invalid customNext mapping.");
        Map<String,String> next=new LinkedHashMap<>();
        for(Map.Entry<String,JsonElement> e:custom.getAsJsonObject().entrySet()) {
            JsonElement v=e.getValue();
            if(!validId(e.getKey()) || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString()
                    || !validId(v.getAsString())) throw bad("Invalid customNext entry identifier.");
            next.put(e.getKey(),v.getAsString());
        }
        return playerSettingsResponse(ports.replacePlayerSettings(revision,mode,next,duration,display,transition));
    }
    private static long match(Request r,String subject) throws Failure {
        String match=r.header("If-Match");
        if(match==null) throw fail(428,"version_required","Supply the current "+subject+" ETag.");
        if(!match.matches("\"[0-9]{1,19}\"")) throw bad("Invalid "+subject+" ETag.");
        return decimal(match.substring(1,match.length()-1));
    }
    private static Response versioned(Response response,long revision) {
        response.headers.put("ETag","\""+revision+"\"");
        return response;
    }
    private Response playlistResponse(Playlist p) {
        return versioned(json(200,Collections.singletonMap("items",p.items)),p.revision);
    }
    private Response playerSettingsResponse(PlayerSettings s) {
        Map<String,Object> payload=new LinkedHashMap<>();
        payload.put("repeatMode",s.repeatMode);payload.put("customNext",s.customNext);payload.put("imageDurationMs",s.imageDurationMs);payload.put("displayMode",s.displayMode);payload.put("transitionDurationMs",s.transitionDurationMs);
        return versioned(json(200,payload),s.revision);
    }
    private Response preview() throws Failure {
        if(claimPreviewRequest(System.nanoTime())) ports.requestPreview();
        PreviewFrame frame=ports.previewFrame();
        long age=frame==null?-1:System.nanoTime()-frame.capturedAtNs;
        if(age<0 || age>2_000_000_000L) return new Response(204,null,new byte[0]);
        Response r=new Response(200,"image/jpeg",frame.jpeg.clone());
        r.headers.put("X-Preview-Age-Ms",Long.toString(age/1_000_000L));
        r.headers.put("X-Preview-Width",Integer.toString(frame.width));
        r.headers.put("X-Preview-Height",Integer.toString(frame.height));
        if(frame.mediaKind!=null)r.headers.put("X-Preview-Media-Kind",frame.mediaKind);
        return r;
    }
    private synchronized boolean claimPreviewRequest(long now) {
        if(previewRequested && now-lastPreviewRequest<1_000_000_000L)return false;
        previewRequested=true;lastPreviewRequest=now;return true;
    }

    private Command command(JsonObject input) throws Failure {
        String action=string(input,"action",32);
        if ("mode".equals(action)) throw fail(400,"use_player_settings","Repeat policy uses /api/v1/player-settings.");
        if (!ACTIONS.contains(action)) throw fail(400,"unknown_action","Unknown playback action.");
        Long revision=input.has("playlistRevision") ? integer(input,"playlistRevision") : null;
        String id="play".equals(action) && input.has("entryId") ? id(input,"entryId") : null;
        Long position="seek".equals(action)?integer(input,"positionMs"):null;
        Long volume="volume".equals(action)?integer(input,"volume"):null;
        if(volume!=null && volume>100) throw bad("Volume must be 0–100.");
        return new Command(action,id,position,volume==null?null:volume.intValue(),null,revision);
    }

    private static JsonObject readObject(Request r) throws Failure, IOException {
        return readObject(r,JSON_LIMIT);
    }
    private static JsonObject readObject(Request r,int limit) throws Failure, IOException {
        requireType(r,"application/json");
        if(r.contentLength>limit) throw fail(413,"body_too_large","JSON exceeds the body limit.");
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        byte[] b=new byte[4096]; int n;
        while((n=r.body.read(b))!=-1) {
            if(out.size()+n>limit) throw fail(413,"body_too_large","JSON exceeds the body limit.");
            out.write(b,0,n);
        }
        if(r.contentLength>=0 && out.size()!=r.contentLength) throw bad("Incomplete JSON body.");
        try {
            String s=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(out.toByteArray())).toString();
            JsonReader reader=new JsonReader(new StringReader(s)); reader.setStrictness(Strictness.STRICT);
            JsonElement value=readElement(reader,0);
            if(reader.peek()!=JsonToken.END_DOCUMENT || !value.isJsonObject()) throw bad("Expected a JSON object.");
            return value.getAsJsonObject();
        } catch (IOException | IllegalStateException | NumberFormatException e) { throw bad("Invalid JSON."); }
    }
    private static JsonElement readElement(JsonReader in,int depth) throws IOException, Failure {
        if(depth>12) throw bad("JSON nesting is too deep.");
        switch(in.peek()) {
            case BEGIN_OBJECT:
                JsonObject o=new JsonObject(); in.beginObject();
                while(in.hasNext()) {
                    String name=in.nextName();
                    if(o.has(name)) throw bad("Duplicate JSON field.");
                    o.add(name,readElement(in,depth+1));
                }
                in.endObject(); return o;
            case BEGIN_ARRAY:
                JsonArray a=new JsonArray(); in.beginArray();
                while(in.hasNext()) a.add(readElement(in,depth+1));
                in.endArray(); return a;
            case STRING: return new JsonPrimitive(in.nextString());
            case NUMBER: return new JsonPrimitive(new java.math.BigDecimal(in.nextString()));
            case BOOLEAN: return new JsonPrimitive(in.nextBoolean());
            case NULL: in.nextNull(); return JsonNull.INSTANCE;
            default: throw bad("Invalid JSON.");
        }
    }
    private static void requireType(Request r,String type) throws Failure {
        String h=r.header("Content-Type");
        if(h==null || !h.split(";",2)[0].trim().equalsIgnoreCase(type))
            throw fail(415,"content_type","Expected "+type+".");
    }
    private static String string(JsonObject o,String key,int max) throws Failure {
        JsonElement e=o.get(key);
        if(e==null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) throw bad("Expected "+key+".");
        String s=e.getAsString(); if(s.isEmpty() || s.length()>max) throw bad("Invalid "+key+".");
        return s;
    }
    private static String mode(JsonObject o,String field) throws Failure {
        String m=string(o,field,32);
        if(!MODES.contains(m)) throw bad("Unknown loop mode."); return m;
    }
    private static String id(JsonObject o,String key) throws Failure {
        String s=string(o,key,128);
        if(!validId(s)) throw bad("Invalid "+key+"."); return s;
    }
    private static boolean validId(String id) {return id.length()<=128 && id.matches("[A-Za-z0-9_-]+");}
    private static long integer(JsonObject o,String key) throws Failure {
        JsonElement e=o.get(key);
        if(e==null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) throw bad("Expected "+key+".");
        return decimal(e.getAsString());
    }
    private static long decimal(String s) throws Failure {
        if(!s.matches("[0-9]{1,19}")) throw bad("Expected a nonnegative integer.");
        try { return Long.parseLong(s); } catch(NumberFormatException e){ throw bad("Number is out of range."); }
    }
    private static Response method(String allow) {
        Response r=error(405,"method_not_allowed","Method is not allowed for this route.");
        r.headers.put("Allow",allow); return r;
    }
    private static Failure bad(String message) { return fail(400,"invalid_request",message); }
    private static Failure fail(int s,String c,String m) { return new Failure(s,c,m); }
    private static Response error(int status,String code,String msg) {
        Map<String,String> e=new LinkedHashMap<>(); e.put("code",code); e.put("message",msg);
        return json(status,Collections.singletonMap("error",e));
    }
    private static Response json(int status,Object o) {
        return new Response(status,"application/json; charset=utf-8",JSON.toJson(o).getBytes(StandardCharsets.UTF_8));
    }
    private static Set<String> set(String... values){ return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(values))); }
    private static long millis(){ return System.nanoTime()/1000000L; }
}

