package com.parental.controller;

import android.app.*;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.*;
import android.graphics.PixelFormat;
import android.os.*;
import android.provider.Settings;
import android.telephony.SmsManager;
import android.Manifest;
import android.content.pm.PackageManager;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
import java.text.SimpleDateFormat;
import java.util.*;

public class MonitorService extends Service {
    private static final String CHANNEL = "usage_monitor";
    private static final int NOTIFICATION_ID = 1001;
    // Handled when HourlyResetReceiver's alarm fires, as a guaranteed, independent
    // path for lifting the block at the top of the hour, on top of the regular
    // polling loop below doing the same thing.
    static final String ACTION_FORCE_HOUR_ROLLOVER = "com.parental.controller.FORCE_HOUR_ROLLOVER";
    private Handler handler;
    private WindowManager windowManager;
    private View bubbleView;
    private WindowManager.LayoutParams bubbleParams;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            // Everything here used to run unguarded. An uncaught exception in a
            // Handler callback can silently stop this loop (or crash the app)
            // with nothing visible to the person watching the phone -- which is
            // exactly how the earlier VPN-launch failure went unnoticed. Now any
            // unexpected error shows up in the notification and the loop keeps
            // going, so a future problem is visible instead of invisible.
            try {
                doTick();
            } catch (Throwable t) {
                updateErrorNotification(t);
            } finally {
                handler.postDelayed(this, 15000);
            }
        }
    };

    private void doTick() {
        if (!AppPrefs.enabled(MonitorService.this)) { stopSelf(); return; }
        performHourlyRollover();
        long now = System.currentTimeMillis();
        long windowStart = AppPrefs.windowStart(this);
        long allowanceMs = AppPrefs.allowanceMinutes(MonitorService.this) * 60 * 1000L;
        long usage = getCombinedUsage(windowStart, now);
        boolean blocked = AppPrefs.blocked(this);
        if (usage >= allowanceMs && !blocked) {
            AppPrefs.setBlocked(this, true);
            Intent vpn = new Intent(MonitorService.this, SelectiveVpnService.class);
            vpn.setAction(SelectiveVpnService.ACTION_BLOCK);
            // Plain startService, not startForegroundService: this runs from a
            // background timer with no visible screen, and Android 12+ can
            // silently refuse a startForegroundService() call made that way.
            // A VPN service doesn't need to be "foreground" anyway -- once
            // establish() succeeds, Android keeps it alive on its own.
            startService(vpn);
        }
        updateNotification(usage, allowanceMs);
    }

    // Lifts the block and sends the hourly SMS report once the clock hour has
    // actually turned over. Safe to call repeatedly (from the regular 15-second
    // loop, from the alarm-triggered path, or both back to back) -- it only acts
    // the first time it notices a given hour boundary, so there's no double
    // reporting or redundant work no matter which trigger notices it first.
    private void performHourlyRollover() {
        long now = System.currentTimeMillis();
        long hourStart = now - (now % 3600000L);
        long currentHourStart = AppPrefs.currentHourStart(this);

        if (currentHourStart == 0) {
            // First tick since this tracking state was last reset (e.g. just after
            // Start monitoring was tapped). Only count usage from when monitoring
            // actually started, so usage from earlier in the clock hour (before
            // Start monitoring was tapped) isn't blocked immediately.
            AppPrefs.setCurrentHourStart(this, hourStart);
            AppPrefs.setWindowStart(this, Math.max(hourStart, AppPrefs.monitorStartTime(this)));
            AppPrefs.setBlocked(this, false);
            return;
        }

        if (hourStart != currentHourStart) {
            sendReport(AppPrefs.windowStart(this), hourStart);
            AppPrefs.setCurrentHourStart(this, hourStart);
            AppPrefs.setWindowStart(this, hourStart);
            AppPrefs.setBlocked(this, false);
            stopService(new Intent(this, SelectiveVpnService.class));
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        createChannel();
        startForeground(NOTIFICATION_ID, notification("Monitoring social media usage"));
        // If this process was killed and is now restarting (e.g. the phone's
        // "Clear All" force-killed it while a block was active), the VPN tunnel
        // died along with the old process, but the persisted "blocked" flag can
        // be left stuck at true. Reset it here so the first tick after a restart
        // correctly re-establishes the block if usage still warrants it, instead
        // of wrongly believing it's already blocked when it no longer is.
        AppPrefs.setBlocked(this, false);
        // Make sure an hourly reset alarm is always scheduled whenever this
        // service is running, regardless of how it was started (the Start
        // monitoring button, a reboot via BootReceiver, or Android restarting it).
        HourlyResetReceiver.scheduleNext(this);
        showFloatingBubble();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_FORCE_HOUR_ROLLOVER.equals(intent.getAction())) {
            try { performHourlyRollover(); } catch (Throwable t) { updateErrorNotification(t); }
        }
        handler.removeCallbacks(tick);
        handler.post(tick);
        return START_STICKY;
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        // Try to come back if the app is swiped away from Recents while monitoring
        // is on. START_STICKY already asks Android to restart the service, this
        // just gives it an immediate nudge.
        if (AppPrefs.enabled(this)) {
            Intent restart = new Intent(getApplicationContext(), MonitorService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(restart); else startService(restart);
        }
    }

    private long getCombinedUsage(long start, long end) {
        if (end <= start) return 0;
        Set<String> selected = AppPrefs.selected(this);
        if (selected.isEmpty()) return 0;

        // Android's aggregated usage-stats API can return stale totals for small,
        // very recent windows (it reports whatever its internal bucket holds, not
        // precisely the queried range). Reading raw foreground/background events
        // instead and summing them ourselves avoids that, and is what fixed usage
        // reading as "already exceeded" right when monitoring was turned on.
        //
        // Look back further than `start` so we can see whether a selected app was
        // already in the foreground when the window began, and correctly count
        // only the portion of that session that falls inside [start, end].
        long lookback = Math.max(0, start - 24L * 60 * 60 * 1000);
        UsageStatsManager manager = (UsageStatsManager) getSystemService(USAGE_STATS_SERVICE);
        UsageEvents events = manager.queryEvents(lookback, end);

        Map<String, Long> foregroundSince = new HashMap<>();
        UsageEvents.Event event = new UsageEvents.Event();
        long total = 0;
        while (events.hasNextEvent()) {
            events.getNextEvent(event);
            String pkg = event.getPackageName();
            if (!selected.contains(pkg)) continue;
            int type = event.getEventType();
            if (type == UsageEvents.Event.MOVE_TO_FOREGROUND || type == UsageEvents.Event.ACTIVITY_RESUMED) {
                foregroundSince.put(pkg, event.getTimeStamp());
            } else if (type == UsageEvents.Event.MOVE_TO_BACKGROUND || type == UsageEvents.Event.ACTIVITY_PAUSED) {
                Long since = foregroundSince.remove(pkg);
                if (since != null) {
                    long from = Math.max(since, start);
                    long to = Math.min(event.getTimeStamp(), end);
                    if (to > from) total += (to - from);
                }
            }
        }
        // Anything still in the foreground at `end` (hasn't backgrounded yet) still
        // counts for the portion of the window it's been open.
        for (Long since : foregroundSince.values()) {
            long from = Math.max(since, start);
            long to = end;
            if (to > from) total += (to - from);
        }
        return total;
    }

    private long getSingleAppUsage(String pkg, long start, long end) {
        if (end <= start) return 0;
        long lookback = Math.max(0, start - 24L * 60 * 60 * 1000);
        UsageStatsManager manager = (UsageStatsManager) getSystemService(USAGE_STATS_SERVICE);
        UsageEvents events = manager.queryEvents(lookback, end);
        UsageEvents.Event event = new UsageEvents.Event();
        Long foregroundSince = null;
        long total = 0;
        while (events.hasNextEvent()) {
            events.getNextEvent(event);
            if (!pkg.equals(event.getPackageName())) continue;
            int type = event.getEventType();
            if (type == UsageEvents.Event.MOVE_TO_FOREGROUND || type == UsageEvents.Event.ACTIVITY_RESUMED) {
                foregroundSince = event.getTimeStamp();
            } else if (type == UsageEvents.Event.MOVE_TO_BACKGROUND || type == UsageEvents.Event.ACTIVITY_PAUSED) {
                if (foregroundSince != null) {
                    long from = Math.max(foregroundSince, start);
                    long to = Math.min(event.getTimeStamp(), end);
                    if (to > from) total += (to - from);
                    foregroundSince = null;
                }
            }
        }
        if (foregroundSince != null) {
            long from = Math.max(foregroundSince, start);
            if (end > from) total += (end - from);
        }
        return total;
    }

    private void sendReport(long start, long end) {
        String number = AppPrefs.phone(this);
        if (number.isEmpty() || checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) return;
        long used = getCombinedUsage(start, end);
        long allowanceMs = AppPrefs.allowanceMinutes(this) * 60 * 1000L;
        StringBuilder report = new StringBuilder("Social media usage ");
        SimpleDateFormat fmt = new SimpleDateFormat("h:mm a", Locale.getDefault());
        report.append(fmt.format(new Date(start))).append(" - ").append(fmt.format(new Date(end))).append("\n");
        for (String pkg : AppPrefs.selected(this)) {
            long appUsage = getSingleAppUsage(pkg, start, end);
            report.append(label(pkg)).append(": ").append(appUsage / 60000).append("m ")
                    .append((appUsage % 60000) / 1000).append("s\n");
        }
        report.append("Combined: ").append(used / 60000).append("m ").append((used % 60000) / 1000)
                .append("s. Limit: ").append(allowanceMs / 60000).append("m. ")
                .append(used >= allowanceMs ? "Limit exceeded." : "Within limit.");
        try {
            SmsManager sms = SmsManager.getDefault();
            ArrayList<String> parts = sms.divideMessage(report.toString());
            sms.sendMultipartTextMessage(number, null, parts, null, null);
        } catch (Exception ignored) { }
    }

    private String label(String pkg) {
        if (pkg.equals("com.instagram.android")) return "Instagram";
        if (pkg.equals("com.facebook.katana")) return "Facebook";
        if (pkg.equals("com.google.android.youtube")) return "YouTube";
        if (pkg.equals("com.snapchat.android")) return "Snapchat";
        if (pkg.equals("com.whatsapp")) return "WhatsApp";
        if (pkg.equals("com.twitter.android")) return "X";
        if (pkg.equals("com.zhiliaoapp.musically")) return "TikTok";
        if (pkg.equals("com.reddit.frontpage")) return "Reddit";
        return pkg;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel c = new NotificationChannel(CHANNEL, "Usage monitoring", NotificationManager.IMPORTANCE_LOW);
            getSystemService(NotificationManager.class).createNotificationChannel(c);
        }
    }

    private Notification notification(String text) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return b.setContentTitle("Social Media Controller").setContentText(text)
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock).setOngoing(true).build();
    }

    private void updateErrorNotification(Throwable t) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        String message = t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
        nm.notify(NOTIFICATION_ID, notification("Monitoring error, will retry: " + message));
    }

    private void updateNotification(long usage, long allowanceMs) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        boolean blocked = AppPrefs.blocked(this);
        nm.notify(NOTIFICATION_ID, notification("Combined usage this hour: " + (usage / 60000) + "m " +
                ((usage % 60000) / 1000) + "s / " + (allowanceMs / 60000) + "m" + (blocked ? " — internet blocked" : "")));
    }

    @Override public void onDestroy() {
        if (handler != null) handler.removeCallbacks(tick);
        hideFloatingBubble();
        super.onDestroy();
    }

    // A small draggable lock icon that stays on screen (over whatever app is
    // open) once monitoring starts, instead of keeping the settings screen
    // open. Tapping it (without dragging) opens the PIN screen before showing
    // the full app. Requires the "display over other apps" permission, which
    // MainActivity asks for before starting monitoring; if it isn't granted
    // this just quietly does nothing; the notification is the fallback.
    private void showFloatingBubble() {
        if (bubbleView != null) return;
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) return;

        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        TextView icon = new TextView(this);
        icon.setText("\uD83D\uDD12");
        icon.setTextSize(20);
        icon.setGravity(Gravity.CENTER);
        icon.setBackgroundResource(R.drawable.bg_bubble);

        int size = (int) (52 * getResources().getDisplayMetrics().density);
        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        bubbleParams = new WindowManager.LayoutParams(
                size, size, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        bubbleParams.gravity = Gravity.TOP | Gravity.START;
        bubbleParams.x = AppPrefs.bubbleX(this);
        bubbleParams.y = AppPrefs.bubbleY(this);

        icon.setOnTouchListener(new View.OnTouchListener() {
            private int startX, startY;
            private float touchX, touchY;
            private boolean moved;

            @Override public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = bubbleParams.x;
                        startY = bubbleParams.y;
                        touchX = event.getRawX();
                        touchY = event.getRawY();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        int dx = (int) (event.getRawX() - touchX);
                        int dy = (int) (event.getRawY() - touchY);
                        if (Math.abs(dx) > 10 || Math.abs(dy) > 10) moved = true;
                        bubbleParams.x = startX + dx;
                        bubbleParams.y = startY + dy;
                        try { windowManager.updateViewLayout(v, bubbleParams); } catch (Exception ignored) { }
                        return true;
                    case MotionEvent.ACTION_UP:
                        AppPrefs.setBubblePosition(MonitorService.this, bubbleParams.x, bubbleParams.y);
                        if (!moved) openLockScreen();
                        return true;
                    default:
                        return false;
                }
            }
        });

        bubbleView = icon;
        try {
            windowManager.addView(bubbleView, bubbleParams);
        } catch (Exception e) {
            // Permission revoked or window type rejected on this device; fail
            // quietly and rely on the notification as the way back in.
            bubbleView = null;
        }
    }

    private void openLockScreen() {
        Intent i = new Intent(this, PinLockActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
    }

    private void hideFloatingBubble() {
        if (bubbleView != null && windowManager != null) {
            try { windowManager.removeView(bubbleView); } catch (Exception ignored) { }
            bubbleView = null;
        }
    }

    @Override public android.os.IBinder onBind(Intent intent) { return null; }
}
