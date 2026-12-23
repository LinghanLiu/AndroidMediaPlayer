from pathlib import Path
d=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c21'); src=d/'app/src/main/java'
sk=src/'androidmediaplayer/playlist'; p=src/'io/github/linghanliu/player'; w=src/'amp/http'
def edit(file,*changes):
 s=file.read_text('utf8')
 for a,b in changes:
  assert s.count(a)==1,(file,s.count(a),a)
  s=s.replace(a,b)
 file.write_bytes(s.encode())
edit(sk/'DevicePlayerSettingsStore.java',
('    public static final int DEFAULT_IMAGE_DURATION_MS = 5000;', '''    public static final int DEFAULT_IMAGE_DURATION_MS = 5000;
    public static final int DEFAULT_TRANSITION_DURATION_MS = 1000;

    public static boolean validTransitionDuration(long ms) {return ms==0 || ms==400 || ms==1000;}'''),
('''        return store.savePlayerSettings(expectedSettingsVersion, repeatMode, customNext, imageDurationMs, displayMode);
    }''','''        return save(expectedSettingsVersion, repeatMode, customNext, imageDurationMs, displayMode, null);
    }

    public Snapshot save(long expectedSettingsVersion, PlaylistPolicy.Mode repeatMode,
                         Map<String, String> customNext, Integer imageDurationMs,
                         DisplayMode displayMode,Integer transitionDurationMs) throws IOException {
        return store.savePlayerSettings(expectedSettingsVersion,repeatMode,customNext,imageDurationMs,displayMode,transitionDurationMs);
    }'''),
('        public final DisplayMode displayMode;','        public final DisplayMode displayMode;\n        public final int transitionDurationMs;'),
('''                 int imageDurationMs, DisplayMode displayMode) {
            if (imageDurationMs''','''                 int imageDurationMs, DisplayMode displayMode) {
            this(settingsVersion,repeatMode,customNext,imageDurationMs,displayMode,DEFAULT_TRANSITION_DURATION_MS);
        }

        Snapshot(long settingsVersion, PlaylistPolicy.Mode repeatMode, Map<String,String> customNext,
                 int imageDurationMs, DisplayMode displayMode,int transitionDurationMs) {
            if(!validTransitionDuration(transitionDurationMs)) throw new IllegalArgumentException("Invalid transition duration");
            this.transitionDurationMs=transitionDurationMs;
            if (imageDurationMs'''))
edit(sk/'MediaPlaylistStore.java',
('    private static final int SETTINGS_MAGIC = 0x414d5333;','    private static final int DISPLAY_SETTINGS_MAGIC = 0x414d5333;\n    private static final int SETTINGS_MAGIC = 0x414d5334;'),
('''                                                                  DevicePlayerSettingsStore.DisplayMode displayMode)
            throws IOException {
        synchronized (LOCK) {''','''                                                                  DevicePlayerSettingsStore.DisplayMode displayMode)
            throws IOException {
        return savePlayerSettings(expectedSettingsVersion,repeatMode,customNext,imageDurationMs,displayMode,null);
    }

    public DevicePlayerSettingsStore.Snapshot savePlayerSettings(long expectedSettingsVersion, PlaylistPolicy.Mode repeatMode,
                                                                  Map<String, String> customNext, Integer imageDurationMs,
                                                                  DevicePlayerSettingsStore.DisplayMode displayMode,
                                                                  Integer transitionDurationMs) throws IOException {
        synchronized (LOCK) {'''),
('''                displayMode == null ? current.displayMode : displayMode);''','''                displayMode == null ? current.displayMode : displayMode,
                transitionDurationMs == null ? current.transitionDurationMs : transitionDurationMs);'''),
('''                            settings.customNext, settings.imageDurationMs, settings.displayMode);''','''                            settings.customNext, settings.imageDurationMs, settings.displayMode,settings.transitionDurationMs);'''),
('''if ((magic != SETTINGS_MAGIC && magic != DURATION_SETTINGS_MAGIC && magic != LEGACY_SETTINGS_MAGIC)''','''if ((magic != SETTINGS_MAGIC && magic != DISPLAY_SETTINGS_MAGIC && magic != DURATION_SETTINGS_MAGIC && magic != LEGACY_SETTINGS_MAGIC)'''),
('''                DevicePlayerSettingsStore.DisplayMode displayMode = legacy ? DevicePlayerSettingsStore.DEFAULT_DISPLAY_MODE
                    : DevicePlayerSettingsStore.parseDisplayMode(in.readUTF());''','''                DevicePlayerSettingsStore.DisplayMode displayMode = magic==SETTINGS_MAGIC || magic==DISPLAY_SETTINGS_MAGIC
                    ? DevicePlayerSettingsStore.parseDisplayMode(in.readUTF()) : DevicePlayerSettingsStore.DEFAULT_DISPLAY_MODE;
                int transition=legacy ? DevicePlayerSettingsStore.DEFAULT_TRANSITION_DURATION_MS : in.readInt();'''),
('''new DevicePlayerSettingsStore.Snapshot(version, mode, jumps, duration, displayMode), legacy''','''new DevicePlayerSettingsStore.Snapshot(version, mode, jumps, duration, displayMode,transition), legacy'''),
('''            out.writeUTF(DevicePlayerSettingsStore.displayModeName(settings.displayMode));''','''            out.writeUTF(DevicePlayerSettingsStore.displayModeName(settings.displayMode));
            out.writeInt(settings.transitionDurationMs);'''))
edit(w/'Routes.java',
('package amp.http;','package amp.http;\n\nimport androidmediaplayer.playlist.DevicePlayerSettingsStore;'),
('''Integer imageDurationMs, String displayMode) throws Failure;''','''Integer imageDurationMs, String displayMode, Integer transitionDurationMs) throws Failure;'''),
('        public final int imageDurationMs;','        public final int imageDurationMs,transitionDurationMs;'),
('''        public PlayerSettings(long revision,String repeatMode,Map<String,String> customNext,int imageDurationMs,String displayMode) {
            if(imageDurationMs''','''        public PlayerSettings(long revision,String repeatMode,Map<String,String> customNext,int imageDurationMs,String displayMode) {
            this(revision,repeatMode,customNext,imageDurationMs,displayMode,DevicePlayerSettingsStore.DEFAULT_TRANSITION_DURATION_MS);
        }
        public PlayerSettings(long revision,String repeatMode,Map<String,String> customNext,int imageDurationMs,String displayMode,int transitionDurationMs) {
            if(!DevicePlayerSettingsStore.validTransitionDuration(transitionDurationMs)) throw new IllegalArgumentException("invalid transition duration");
            this.transitionDurationMs=transitionDurationMs;
            if(imageDurationMs'''),
('''        boolean durationProvided=input.has("imageDurationMs"), displayProvided=input.has("displayMode");
        if(input.size()!=(2+(durationProvided?1:0)+(displayProvided?1:0))''','''        boolean durationProvided=input.has("imageDurationMs"), displayProvided=input.has("displayMode"), transitionProvided=input.has("transitionDurationMs");
        if(input.size()!=(2+(durationProvided?1:0)+(displayProvided?1:0)+(transitionProvided?1:0))'''),
('''require repeatMode and customNext; imageDurationMs and displayMode are optional.''','''require repeatMode and customNext; imageDurationMs, displayMode and transitionDurationMs are optional.'''),
('''        String mode=mode(input,"repeatMode");''','''        Integer transition=null;
        if(transitionProvided) {
            long ms=integer(input,"transitionDurationMs");
            if(!DevicePlayerSettingsStore.validTransitionDuration(ms))
                throw bad("transitionDurationMs must be 0, 400, or 1000.");
            transition=(int)ms;
        }
        String mode=mode(input,"repeatMode");'''),
('''replacePlayerSettings(revision,mode,next,duration,display)''','''replacePlayerSettings(revision,mode,next,duration,display,transition)'''),
('''payload.put("displayMode",s.displayMode);''','''payload.put("displayMode",s.displayMode);payload.put("transitionDurationMs",s.transitionDurationMs);'''))
edit(w/'StorePlayerPorts.java',
('''Integer imageDurationMs,String displayMode) throws Routes.Failure''','''Integer imageDurationMs,String displayMode,Integer transitionDurationMs) throws Routes.Failure'''),
('''displayMode==null?null:DevicePlayerSettingsStore.parseDisplayMode(displayMode));''','''displayMode==null?null:DevicePlayerSettingsStore.parseDisplayMode(displayMode),transitionDurationMs);'''),
('''DevicePlayerSettingsStore.displayModeName(s.displayMode));''','''DevicePlayerSettingsStore.displayModeName(s.displayMode),s.transitionDurationMs);'''))
