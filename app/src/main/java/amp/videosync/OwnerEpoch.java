package amp.videosync;

/** Ownership epochs never repeat; old native callbacks may release only their own explicit playback ID. */
public final class OwnerEpoch {
    private long current, next;
    public synchronized long replace(){
        if(next==Long.MAX_VALUE)throw new IllegalStateException("Epoch exhausted");
        return current=++next;
    }
    public synchronized boolean matches(long owner){return owner>0&&current==owner;}
    public synchronized boolean retire(long owner){
        if(!matches(owner))return false;
        current=0;return true;
    }
}