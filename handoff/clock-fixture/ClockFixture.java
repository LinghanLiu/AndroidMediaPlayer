package io.github.linghanliu.player;

public final class ClockFixture {
    private static int total;
    private static void eq(long value,long expected,String title) {
        if(value!=expected) throw new AssertionError(title+": "+value+" != "+expected);
        total++;
        System.out.println("PASS "+title);
    }
    public static void main(String[] args) {
        StillPlaybackClock c=new StillPlaybackClock(5000);
        eq(c.position(30000),0,"timing waits for decoded surface");
        c.start(50000);
        eq(c.position(50123),123,"monotonic elapsed");
        c.pause(51300);
        eq(c.position(99999),1300,"paused time remains frozen");
        eq(c.remaining(99999),3700,"remaining value while paused");
        c.start(105000);
        eq(c.position(106000),2300,"resume continues only remaining time");
        eq(c.remaining(108700),0,"EOF exactly after remaining duration");
        eq(c.position(120000),5000,"no overrun beyond duration");
        c.pause(120000);
        eq(c.position(121000),5000,"held end does not reset or flash");
        eq(c.seek(2600,122000)?1:0,1,"seek within current duration");
        eq(c.position(123000),2600,"paused seek updates frozen position");
        eq(c.seek(5001,122000)?1:0,0,"seek beyond still duration rejected");
        c.start(125000);
        eq(c.position(124999),2600,"backward input cannot decrease base time");
        eq(c.remaining(127400),0,"resumed seek reaches EOF once");
        for(int bad:new int[]{0,249,600001}) {
            int rejected=0;
            try {new StillPlaybackClock(bad);}catch(IllegalArgumentException expected){rejected=1;}
            eq(rejected,1,"range rejects "+bad);
        }
        eq(new StillPlaybackClock(250).remaining(0),250,"minimum still duration");
        eq(new StillPlaybackClock(600000).remaining(0),600000,"maximum still duration");
        System.out.println("C08 clock "+total+"/"+total);
    }
}