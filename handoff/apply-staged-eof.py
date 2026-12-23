from pathlib import Path
p=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c20\app\src\main\java\io\github\linghanliu\player\V1PlaybackPorts.java')
s=p.read_text(encoding='utf8')
changes=[
('    private long nextCommand, stateSeq, lastPlaybackId;', '    private long nextCommand, stateSeq, lastPlaybackId;\n    private final DeferredPlaybackEof eof=new DeferredPlaybackEof();'),
('                adHoc=true; activeOnDemand=false;', '                eof.committed();eof.start();\n                adHoc=true; activeOnDemand=false;'),
('    private void stopActive(long receipt,String detail) {\n        cancelWork(detail);','    private void stopActive(long receipt,String detail) {\n        eof.stop();\n        cancelWork(detail);'),
('        boolean image=kind==PlaylistPolicy.Media.STILL_IMAGE;\n        if(image) {','        boolean image=kind==PlaylistPolicy.Media.STILL_IMAGE;\n        if(image) {\n            eof.start();'),
('            applyDisplay(s);\n            lastPlaybackId=playback.playOwned','            applyDisplay(s);\n            eof.start();\n            lastPlaybackId=playback.playOwned'),
('''            // Staging can fail while the previous video still owns the playback generation.
            if(pendingVisit && event.type==PlaybackController.EventType.ERROR &&
                    event.commandId==lastPlaybackId && event.snapshot.playId!=lastPlaybackId) {
                pendingVisit=false;targetEntry=committedEntry;lastPlaybackId=event.snapshot.playId;
            }''','''            // The old video still owns its real generation during image staging.
            if(!adHoc && pendingVisit && event.type==PlaybackController.EventType.COMPLETED &&
                    event.commandId==event.snapshot.playId && event.snapshot.playId!=lastPlaybackId) {
                eof.defer(event.snapshot.playId);
            }
            if(pendingVisit && event.type==PlaybackController.EventType.ERROR &&
                    event.commandId==lastPlaybackId && event.snapshot.playId!=lastPlaybackId) {
                pendingVisit=false;targetEntry=committedEntry;lastPlaybackId=event.snapshot.playId;
                final long restored=lastPlaybackId;
                if(eof.recover(restored,event.snapshot.phase==PlaybackController.Phase.COMPLETED))
                    owner.post(() -> naturalEnd(restored));
            }'''),
('            if(event.type==PlaybackController.EventType.PREPARING) reconcileActiveLoop();','''            if(event.type==PlaybackController.EventType.PREPARING) {
                eof.committed(); // The replacement now owns the controller; stale EOF is not replayable.
                reconcileActiveLoop();
            }'''),
('|| playback.getState().phase!=PlaybackController.Phase.COMPLETED || pendingVisit) return;','|| playback.getState().phase!=PlaybackController.Phase.COMPLETED || pendingVisit || !eof.claim(ended)) return;')
]
for a,b in changes:
 assert s.count(a)==1,(s.count(a),a)
 s=s.replace(a,b)
p.write_bytes(s.encode())
