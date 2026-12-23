package io.github.linghanliu.player;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

/** API 33 opt-in debug lab only, with a genuine foreground notification and no silent auto-launch. */
public final class BootWebService extends Service {
    private static final String CHANNEL="amp-developer-boot-web";
    private static final int NOTICE=23039;
    private BootWebRuntime runtime;

    static void startForLab(Context source) {
        Context context=source.getApplicationContext();
        if(!BootWebRuntime.supported(context))return;
        try {context.startForegroundService(new Intent(context,BootWebService.class));}
        catch(IllegalStateException | SecurityException policyDenied) {
            android.util.Log.w("AmpBootWeb","Foreground service start denied by platform.");
        }
    }

    @Override public int onStartCommand(Intent intent,int flags,int id) {
        if(!BootWebRuntime.supported(this)){stopSelf(id);return START_NOT_STICKY;}
        NotificationManager n=getSystemService(NotificationManager.class);
        NotificationChannel channel=new NotificationChannel(CHANNEL,"Player web management",NotificationManager.IMPORTANCE_LOW);
        n.createNotificationChannel(channel);
        Intent open=new Intent(this,PlayerActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent click=PendingIntent.getActivity(this,0,open,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        Notification notification=new Notification.Builder(this,CHANNEL)
            .setSmallIcon(R.drawable.icon).setContentTitle("Player web management")
            .setContentText("Open the player on this box to control playback.")
            .setContentIntent(click).setOngoing(true).build();
        startForeground(NOTICE,notification);
        if(runtime==null)runtime=BootWebRuntime.attachService(this,this);
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent ignored){return null;}
    @Override public void onDestroy() {
        if(runtime!=null)runtime.detachService(this);
        runtime=null;
        super.onDestroy();
    }
}
