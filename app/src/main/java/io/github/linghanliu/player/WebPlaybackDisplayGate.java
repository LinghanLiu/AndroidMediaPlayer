package io.github.linghanliu.player;

import amp.http.Routes;

/** Snapshot lease for commands; becoming ready again never revives an old request. */
final class WebPlaybackDisplayGate {
    private final boolean required;
    private volatile Object lease;
    WebPlaybackDisplayGate(boolean required) {
        this.required=required;
        lease=required?null:new Object();
    }
    Object lease() { return lease; }
    Object requireLease() throws Routes.Failure {
        Object current=lease;
        if(current==null)throw new Routes.Failure(503,"display_unavailable","请在盒子上打开播放器后再控制播放。");
        return current;
    }
    static Routes.State unavailable(long seq,long revision,String mode) {
        return new Routes.State("display_unavailable",null,0,0,0,mode,seq,revision,false,null);
    }
    boolean isCurrent(Object pending) { return pending!=null && pending==lease; }
    synchronized boolean setReady(boolean ready) {
        if(!required || (lease!=null)==ready)return false;
        lease=ready?new Object():null;
        return !ready;
    }
}
