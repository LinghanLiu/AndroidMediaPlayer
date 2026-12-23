package io.github.linghanliu.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Unlocked boot only; does not launch a user-visible playback Activity. */
public final class BootWebReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context,Intent intent) {
        if(intent!=null && Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction()))
            BootWebService.startForLab(context);
    }
}
