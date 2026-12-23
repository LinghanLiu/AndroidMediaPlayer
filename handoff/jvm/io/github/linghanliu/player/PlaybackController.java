package io.github.linghanliu.player;
class PlaybackController {
 interface SwitchEffects {
  V1StillSurface.PostedFrame retainStill();
  void arm(long id,V1StillSurface.PostedFrame still,boolean incomingVideo);
  void onVideoFirstFrame(long id);
  void onVideoSurfaceLost(); boolean revealStill(android.graphics.Bitmap image,boolean fill,Runnable done); void stillSurfacePosted();
  void requestTransparentWarm(long id,String timing); void cut();
 }
 enum Phase { IDLE, PREPARED, PLAYING, ERROR }
 enum EventType { PREPARED, PLAYING, STOPPED, COMPLETED, ERROR }
 static class Snapshot { boolean blank,imageOutputReady,videoOutputReady; long playId; Phase phase; String mediaKind; }
 static class Event { Snapshot snapshot;EventType type; }
}
