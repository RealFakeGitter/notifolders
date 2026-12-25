package io.github.realfakegitter.notifolders;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            context.startService(new Intent(context, SummaryService.class));
        } catch (Throwable ignored) {
        }
    }
}
