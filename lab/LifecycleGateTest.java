package amp.videosync;

public final class LifecycleGateTest {
    public static void main(String[] args)throws Exception{
        ForegroundGate gate=new ForegroundGate();OwnerEpoch group=new OwnerEpoch();
        ok(gate.ticket()==0);
        gate.surface(true);ok(gate.ticket()==0);
        gate.foreground(true);long a=gate.ticket();long old=group.replace();ok(gate.allows(a)&&group.matches(old));
        gate.foreground(false);ok(!gate.allows(a)&&gate.ticket()==0);
        ok(group.retire(old));
        gate.foreground(true);long b=gate.ticket(), fresh=group.replace();ok(gate.allows(b)&&!gate.allows(a)&&group.matches(fresh));
        java.util.concurrent.atomic.AtomicLong nativeOwner=new java.util.concurrent.atomic.AtomicLong(fresh);
        java.util.concurrent.CompletableFuture<Void> late=java.util.concurrent.CompletableFuture.runAsync(()->{
            if(gate.allows(a)&&group.matches(old))nativeOwner.set(old);
            // STOP explicitly owns old ID only. Compare-and-clear must not affect the replacement.
            nativeOwner.compareAndSet(old,0);
        });
        late.get();ok(nativeOwner.get()==fresh);
        ok(!group.retire(old)&&group.matches(fresh));
        gate.surface(false);ok(gate.ticket()==0&&!gate.allows(b));
        gate.foreground(false);gate.foreground(true);ok(gate.ticket()==0);
        gate.surface(true);long now=gate.ticket();ok(now!=0&&now!=b);
        gate.revoke();ok(!gate.allows(now)&&gate.ticket()!=0);
        gate.close();gate.surface(true);gate.foreground(true);ok(gate.ticket()==0);
        System.out.println("LifecycleGate: 13 checks passed; foreground+Surface order, old callback, stale owner stop.");
    }
    private static void ok(boolean v){if(!v)throw new AssertionError("Lifecycle gate");}
}