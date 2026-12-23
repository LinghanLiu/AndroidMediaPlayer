package amp.videosync;
import static amp.videosync.GroupBarrier.Action.*;
public final class GroupBarrierTest {
    private static int checks;
    private static final long MS=1_000_000L, epoch=71;
    private static final String MEDIA="abababababababababababababababababababababababababababababababab";
    public static void main(String[] args){
        GroupBarrier leader=new GroupBarrier(),follower=new GroupBarrier();
        leader.link(epoch);follower.link(epoch);
        check(leader.prepare(epoch,1,MEDIA,0)&&follower.prepare(epoch,1,MEDIA,0),"same explicit media");
        check(!follower.readiness(epoch,1,MEDIA,0,true,false,true)&&!follower.arm(epoch,2,1,0,1250*MS),"single READY cannot arm");
        check(!follower.readiness(epoch,1,MEDIA.replace('a','c'),0,true,true,true),"wrong digest");
        check(leader.readiness(epoch,1,MEDIA,0,true,true,true)&&follower.readiness(epoch,1,MEDIA,0,true,true,true),"both ready");
        check(leader.arm(epoch,2,1,0,1250*MS)&&follower.arm(epoch,2,1,0,1260*MS),"future deadlines");
        check(!leader.commit(epoch,2,1,10*MS),"unconfirmed ARM");
        check(leader.peerArmed(epoch,2)&&follower.peerArmed(epoch,2),"both ARM acknowledgements");
        check(leader.commit(epoch,2,1,10*MS)&&follower.commit(epoch,2,1,20*MS),"commit");
        check(leader.tick(80*MS)==WAIT&&follower.tick(88*MS)==WAIT,"not immediately started");
        for(int i=1;i<=5;i++){
            check(leader.pulse(epoch,2+i,1,i*230*MS)&&follower.pulse(epoch,2+i,1,(i*230+10)*MS),"leases held");
        }
        check(!leader.pulse(epoch-1,100,1,1200*MS),"old epoch pulse rejected");
        check(leader.tick(1250*MS)==START_NATIVE&&follower.tick(1260*MS)==START_NATIVE,"each starts at planned local deadline");
        check(leader.tick(1251*MS)==WAIT,"native start one-shot");
        check(leader.tick(1610*MS)==STOP_NATIVE&&follower.disconnect(epoch)==STOP_NATIVE,"lease loss and disconnect release");
        follower.link(epoch+1);
        check(!follower.prepare(epoch,150,MEDIA,0),"fresh epoch rejects old job");
        System.out.println("GroupBarrier: "+checks+" checks passed; authenticated transport is tested separately.");
    }
    private static void check(boolean ok,String label){if(!ok)throw new AssertionError(label);checks++;}
}