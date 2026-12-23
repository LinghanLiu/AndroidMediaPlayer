from pathlib import Path
p=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c211\app\src\main\java\io\github\linghanliu\player\PlaybackController.java')
s=p.read_text('utf8')
old=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c21\app\src\main\java\io\github\linghanliu\player\PlaybackController.java').read_text('utf8')
begin=s[s.index('private void beginDirectStill('):s.index('private void commitVideoStill(')]
commit=s[s.index('private void commitVideoStill('):s.index('private void cancelVideoStill(')]
cancel=s[s.index('private void cancelVideoStill('):s.index('private void interruptVideoStill(')]
stage=s[s.index('private void acceptVideoStill('):s.index('private void beginDirectStill(')]
checks={
 'old red: 0 prematurely took ordinary release-before-decode path': 'animate && fadeMs>0 && switchEffects!=null && canKeepVideo()' in old,
 'active source plus decoded normal bitmap only, no alpha/flatten for OFF': stage.index('if(job.fadeMs==0)') < stage.index('job.reveal=') and 'if(job.fadeMs>0) {\n                    Bitmap opaque' in s,
 'no old pause/release, no overlay while waiting for first normal post': all(x not in begin for x in ('old.pause','releaseSession','switchEffects','capture(')) and 'stillSurface.present(job.bitmap' in begin,
 'only actual normal post queues ownership transfer with stale-token guard': 'if(videoStill!=job || job.directPosted)' in begin and 'job.directPosted=true' in begin and 'main.post(() -> commitVideoStill(job,false))' in begin and 'if(videoStill!=job) return;' in commit,
 'success never arms curtain, releases only at commit, reuses already-posted still': '!job.directPosted && switchEffects!=null' in commit and 'if(job.directPosted)' in commit and 'stillPresented(gen); // existing' in commit,
 'timeout bounded and deliberately returns ordinary fallback': 'DIRECT_STILL_POST_MS=350L' in s and 'commitVideoStill(job,false)' in begin and 'postDelayed(job.deadline,DIRECT_STILL_POST_MS)' in begin,
 'cancel invalidates job before clearing provisional still, then regains media': cancel.index('videoStill=null;') < cancel.index('stillSurface.present(null,null)') < cancel.index('job.input.close()'),
}
for k,v in checks.items(): print('PASS' if v else 'FAIL',k)
assert all(checks.values())
