package io.github.linghanliu.player;
class PlaybackController {
 interface SwitchEffects {
  V1StillSurface.PostedFrame retainStill();
  void arm(long id,V1StillSurface.PostedFrame still,boolean incomingVideo,int fadeMs);
  void onVideoFirstFrame(long id);
  void onVideoSurfaceLost(); boolean revealStill(android.graphics.Bitmap image,boolean fill,int fadeMs,Runnable done,Runnable failed); void stillSurfacePosted();
  void cut();
 }
 enum Phase { IDLE, PREPARED, PLAYING, ERROR }
 enum EventType { PREPARED, PLAYING, STOPPED, COMPLETED, ERROR }
 static class Snapshot { boolean blank,imageOutputReady,videoOutputReady; long playId; Phase phase; String mediaKind; }
 static class Event { Snapshot snapshot;EventType type; }
}
