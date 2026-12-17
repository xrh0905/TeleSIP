package org.telesip.probe;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Debug-only trigger for the active A call:
 * adb shell am broadcast -n org.telesip.probe/.VideoCommand \
 *   -a org.telesip.probe.VIDEO_COMMAND --es cmd remote_upgrade
 */
public class VideoCommand extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String cmd = intent == null ? null : intent.getStringExtra("cmd");
        String result = Calls.command(cmd);
        Main.log(context, "VIDEO cmd " + cmd + " -> " + result);
    }
}
