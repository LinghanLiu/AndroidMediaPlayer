package io.github.linghanliu.player;

import android.content.Context;
import android.os.Build;
import android.os.Looper;

/** One TLS/store/renderer owner for the opt-in lab's foreground service and optional local Activity. */
final class BootWebRuntime {
    private static BootWebRuntime current;
    final PlaybackController playback;
    final V1SurfacePreview preview;
    final V1HttpHost lan;
    private Object activityOwner,serviceOwner;

    private BootWebRuntime(Context context) {
        playback=new PlaybackController(context);
        preview=new V1SurfacePreview(playback);
        lan=new V1HttpHost(context,playback,preview,new WebPlaybackDisplayGate(true));
        lan.observe(null);
    }

    static boolean supported(Context context) {
        return BuildConfig.AMP_BOOT_WEB_LAB && Build.VERSION.SDK_INT==33 && DevOwnedWebTlsLab.enabled(context) &&
            (!BuildConfig.AMP_EXISTING_DEVELOPER_DEVICE || DevOwnedWebTlsLab.hasExplicitConfig(context));
    }

    static BootWebRuntime attachScreen(Context context,Object token) {
        BootWebRuntime runtime=acquire(context);
        if(runtime.activityOwner!=token)runtime.lan.displayReady(false);
        runtime.activityOwner=token;
        return runtime;
    }

    static BootWebRuntime attachService(Context context,Object token) {
        BootWebRuntime runtime=acquire(context);
        runtime.serviceOwner=token;
        return runtime;
    }

    private static BootWebRuntime acquire(Context context) {
        if(Looper.myLooper()!=Looper.getMainLooper() || !supported(context))
            throw new IllegalStateException("Boot web lab is unavailable on this process.");
        if(current==null)current=new BootWebRuntime(context.getApplicationContext());
        return current;
    }

    boolean isScreen(Object token) {return activityOwner==token;}
    void displayReady(Object token,boolean ready) {
        if(isScreen(token))lan.displayReady(ready);
    }

    void detachScreen(Object token) {
        if(activityOwner!=token)return;
        lan.displayReady(false);
        lan.observe(null);
        activityOwner=null;
        releaseIfUnused();
    }

    void detachService(Object token) {
        if(serviceOwner!=token)return;
        serviceOwner=null;
        releaseIfUnused();
    }

    private void releaseIfUnused() {
        if(serviceOwner!=null || activityOwner!=null)return;
        if(current==this)current=null;
        lan.close();
        preview.close();
        playback.close();
    }
}
