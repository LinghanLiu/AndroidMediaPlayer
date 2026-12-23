from pathlib import Path
base=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c18d')
def change(file, pairs):
    s=file.read_bytes()
    for old,new in pairs:
        import re
        pat=b'\r?\n'.join(re.escape(x.encode()) for x in old.split('\n'))
        matches=list(re.finditer(pat,s))
        assert len(matches)==1,(file,old)
        m=matches[0]
        nl=b'\r\n' if b'\r\n' in m.group() else b'\n'
        s=s[:m.start()]+nl.join(x.encode() for x in new.split('\n'))+s[m.end():]
    file.write_bytes(s)
p=base/'app/src/main/java/io/github/linghanliu/player'
change(p/'V1Crossfade.java',[
('lastCapture=-MIN_CAPTURE_INTERVAL_MS, playId, visualEpoch;', 'lastCapture=-MIN_CAPTURE_INTERVAL_MS, playId, visualEpoch, diagnosticSeq;'),
('        final Bitmap target;', '        final long allocateStart=SystemClock.uptimeMillis();\n        final Bitmap target;'),
('''        try {
            PixelCopy.request(source,target,result -> {
                copyInFlight=false;
                if(result==PixelCopy.SUCCESS && !closed && foreground && captureEpoch==visualEpoch &&
                        source.isShown() && source.getHolder().getSurface().isValid() &&
                        at.matchesViewport(source.getWidth(),source.getHeight()) &&
                        at.matchesViewport(plane.getWidth(),plane.getHeight()) &&
                        (image || source.getScaleX()==sx && source.getScaleY()==sy)) {
                    // A legitimately dark frame is valid. This telemetry says only what was copied.
                    android.util.Log.i("V1Crossfade","Exact "+frame.kind+" snapshot "+at.width+"x"+at.height+
                        " on "+at.viewportWidth+"x"+at.viewportHeight+" in "+(SystemClock.uptimeMillis()-now)+" ms");
                    complete.accept(frame);
                } else {frame.recycle();complete.accept(null);}
            },main);
        } catch(IllegalStateException | IllegalArgumentException unavailable) {
            copyInFlight=false;frame.recycle();complete.accept(null);
        }''',
'''        final long diagnosticId=++diagnosticSeq;
        final long submit=SystemClock.uptimeMillis();
        // Same main-looper handler; no new capture, thread, bitmap or queued task.
        try {
            PixelCopy.request(source,target,result -> {
                final long callback=SystemClock.uptimeMillis();
                final boolean staleEpoch=captureEpoch!=visualEpoch;
                copyInFlight=false;
                try {
                    if(result==PixelCopy.SUCCESS && !closed && foreground && captureEpoch==visualEpoch &&
                            source.isShown() && source.getHolder().getSurface().isValid() &&
                            at.matchesViewport(source.getWidth(),source.getHeight()) &&
                            at.matchesViewport(plane.getWidth(),plane.getHeight()) &&
                            (image || source.getScaleX()==sx && source.getScaleY()==sy)) {
                        // A legitimately dark frame is valid. This telemetry says only what was copied.
                        android.util.Log.i("V1Crossfade","Exact "+frame.kind+" snapshot "+at.width+"x"+at.height+
                            " on "+at.viewportWidth+"x"+at.viewportHeight+" in "+(SystemClock.uptimeMillis()-now)+" ms");
                        complete.accept(frame);
                    } else {frame.recycle();complete.accept(null);}
                } finally {
                    // The raw status/time survives stale epoch, failed copy, and any later consumer filtering.
                    android.util.Log.i("V1CopyDiag","copy="+diagnosticId+" callbackAtMs="+callback+
                        " sinceSubmitMs="+(callback-submit)+" rawStatus="+result+" staleEpoch="+staleEpoch);
                }
            },main);
            final long returned=SystemClock.uptimeMillis();
            android.util.Log.i("V1CopyDiag","copy="+diagnosticId+" kind="+frame.kind+" target="+at.width+"x"+at.height+
                " captureAtMs="+now+" allocStartAtMs="+allocateStart+" submitAtMs="+submit+
                " returnedAtMs="+returned+" requestMs="+(returned-submit));
        } catch(IllegalStateException | IllegalArgumentException unavailable) {
            final long thrown=SystemClock.uptimeMillis();
            copyInFlight=false;frame.recycle();complete.accept(null);
            android.util.Log.i("V1CopyDiag","copy="+diagnosticId+" kind="+frame.kind+" target="+at.width+"x"+at.height+
                " captureAtMs="+now+" allocStartAtMs="+allocateStart+" submitAtMs="+submit+
                " thrownAtMs="+thrown+" exception="+unavailable.getClass().getSimpleName());
        }''')])
change(p/'PlaybackController.java',[
('android.util.Log.i("V1Crossfade","Exact snapshot deadline expired; no low-resolution fallback");','''final long dispatched=SystemClock.uptimeMillis();
            android.util.Log.i("V1Crossfade","Exact snapshot deadline expired; no low-resolution fallback"+
                " deadlineAtMs="+job.captureDeadline+" dispatchedAtMs="+dispatched);''')])
change(base/'app/build.gradle',[('versionCode 21','versionCode 22'),("versionName '1.0.0-v1-http-c17.1'","versionName '1.0.0-v1-http-c18d-unpublished'")])
