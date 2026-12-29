package io.github.linghanliu.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Automatically relaunches PlayerActivity after a native PackageInstaller silent OTA self-upgrade.
 */
public final class OtaRelaunchReceiver extends BroadcastReceiver {
    private static final String TAG = "AmpOta";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) return;
        Log.i(TAG, "Package replaced via native OTA; relaunching home/player activity");
        Intent home = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .setPackage(context.getPackageName());
        Intent launch;
        if (context.getPackageManager().resolveActivity(home, 0) != null) {
            launch = new Intent().setClassName(context, "io.github.linghanliu.player.DedicatedPlayerHome");
        } else {
            launch = new Intent(context, PlayerActivity.class);
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            context.startActivity(launch);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not relaunch PlayerActivity after OTA: " + e.getMessage());
        }
    }
}
