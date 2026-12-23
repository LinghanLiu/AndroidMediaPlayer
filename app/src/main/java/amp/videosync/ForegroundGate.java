package amp.videosync;

/** Both UI visibility and current Surface are needed. Invalidates old tickets across any transition. */
public final class ForegroundGate {
    private boolean foreground,surface,closed;
    private long epoch=1;
    public synchronized void foreground(boolean visible){
        if(foreground!=visible){foreground=visible;bump();}
    }
    public synchronized void surface(boolean usable){
        if(surface!=usable){surface=usable;bump();}
    }
    public synchronized long ticket(){return !closed&&foreground&&surface?epoch:0;}
    public synchronized boolean allows(long ticket){return ticket!=0&&ticket()==ticket;}
    public synchronized void revoke(){bump();}
    public synchronized void close(){closed=true;bump();}
    private void bump(){if(epoch==Long.MAX_VALUE)closed=true;else epoch++;notifyAll();}
}