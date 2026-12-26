package com.parental.controller;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Fires once at the top of every hour via an exact alarm, independent of
 * MonitorService's own 15-second polling loop. MonitorService's loop already
 * lifts the block at the hour boundary on its own, but relying on a single
 * mechanism meant that if that loop was ever delayed or restarted at the
 * wrong moment, the block could outlive the hour it was meant to end with.
 * This alarm is a guarantee: whatever else is happening, internet access to
 * the selected apps is forced back on at the top of every hour.
 */
public class HourlyResetReceiver extends BroadcastReceiver {

    @Override public void onReceive(Context context, Intent intent) {
        if (AppPrefs.enabled(context)) {
            // Tell MonitorService to run its own rollover (this sends the hourly
            // SMS report and resets its counters) rather than duplicating that
            // logic here. If MonitorService isn't running for some reason, this
            // also starts it.
            Intent rollover = new Intent(context, MonitorService.class);
            rollover.setAction(MonitorService.ACTION_FORCE_HOUR_ROLLOVER);
            if (android.os.Build.VERSION.SDK_INT >= 26) context.startForegroundService(rollover);
            else context.startService(rollover);

            // Force the network-level unblock immediately too, as a direct
            // guarantee that doesn't depend on MonitorService succeeding above.
            context.stopService(new Intent(context, SelectiveVpnService.class));
        }
        scheduleNext(context);
    }

    static void scheduleNext(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        long now = System.currentTimeMillis();
        long nextHour = (now - (now % 3600000L)) + 3600000L;
        PendingIntent pi = pendingIntent(context);
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextHour, pi);
        } catch (SecurityException e) {
            // Exact-alarm permission unavailable on this device/setting; still
            // schedule an approximate, Doze-aware alarm rather than none at all.
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextHour, pi);
        }
    }

    static void cancel(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am != null) am.cancel(pendingIntent(context));
    }

    private static PendingIntent pendingIntent(Context context) {
        Intent intent = new Intent(context, HourlyResetReceiver.class);
        return PendingIntent.getBroadcast(context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
