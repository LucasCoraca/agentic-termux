package com.termux.app;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Sees the notifications other apps post, once the user allows it in Android's settings, so the
 * agent can tell them what came in. Nothing is stored: what was seen is kept in memory only,
 * and only while the app is running.
 */
public final class AgentNotificationListener extends NotificationListenerService {

    /** One notification, as the agent is shown it. */
    public static final class Entry {
        public String key = "";
        public String app = "";
        public String packageName = "";
        public String title = "";
        public String text = "";
        public long time;
        public boolean ongoing;
    }

    private static final int MAX_RECENT = 200;
    private static final Deque<Entry> sRecent = new ArrayDeque<>();
    private static volatile AgentNotificationListener sInstance;

    /** Whether the user turned this on under Android's "notification access". */
    public static boolean enabled(Context context) {
        String flat = Settings.Secure.getString(context.getContentResolver(), "enabled_notification_listeners");
        String me = new ComponentName(context, AgentNotificationListener.class).flattenToString();
        if (flat == null) {
            return false;
        }
        for (String name : flat.split(":")) {
            ComponentName c = ComponentName.unflattenFromString(name);
            if (c != null && c.flattenToString().equals(me)) {
                return true;
            }
        }
        return false;
    }

    /** True once Android has connected the listener (shortly after it is allowed, and after a start). */
    public static boolean connected() {
        return sInstance != null;
    }

    /** What is in the notification shade now, newest first; null while not connected. */
    public static List<Entry> showing() {
        AgentNotificationListener listener = sInstance;
        if (listener == null) {
            return null;
        }
        List<Entry> out = new ArrayList<>();
        try {
            StatusBarNotification[] active = listener.getActiveNotifications();
            if (active != null) {
                for (StatusBarNotification sbn : active) {
                    Entry e = listener.entry(sbn);
                    if (e != null) {
                        out.add(e);
                    }
                }
            }
        } catch (RuntimeException e) {
            return null; // Disconnected in between.
        }
        out.sort((a, b) -> Long.compare(b.time, a.time));
        return out;
    }

    /** What was posted since the app started, newest first, also what the user already swiped away. */
    public static List<Entry> recent() {
        synchronized (sRecent) {
            List<Entry> out = new ArrayList<>(sRecent);
            java.util.Collections.reverse(out);
            return out;
        }
    }

    @Override
    public void onListenerConnected() {
        sInstance = this;
    }

    @Override
    public void onListenerDisconnected() {
        if (sInstance == this) {
            sInstance = null;
        }
    }

    @Override
    public void onDestroy() {
        if (sInstance == this) {
            sInstance = null;
        }
        super.onDestroy();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        Entry e = entry(sbn);
        if (e == null || e.ongoing) {
            return;
        }
        synchronized (sRecent) {
            // An app updating its notification replaces what was kept of it.
            sRecent.removeIf(old -> old.key.equals(e.key));
            sRecent.addLast(e);
            while (sRecent.size() > MAX_RECENT) {
                sRecent.removeFirst();
            }
        }
    }

    private Entry entry(StatusBarNotification sbn) {
        if (sbn == null || getPackageName().equals(sbn.getPackageName())) {
            return null; // Its own notifications are not news to it.
        }
        Notification n = sbn.getNotification();
        if (n == null || (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) {
            return null;
        }
        Bundle extras = n.extras;
        Entry e = new Entry();
        e.key = sbn.getKey();
        e.packageName = sbn.getPackageName();
        e.time = sbn.getPostTime();
        e.ongoing = sbn.isOngoing();
        CharSequence title = extras == null ? null : extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence big = extras == null ? null : extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        CharSequence text = big != null ? big : extras == null ? null : extras.getCharSequence(Notification.EXTRA_TEXT);
        e.title = title == null ? "" : title.toString().trim();
        e.text = text == null ? "" : text.toString().trim();
        if (e.title.isEmpty() && e.text.isEmpty()) {
            return null;
        }
        try {
            PackageManager pm = getPackageManager();
            e.app = pm.getApplicationLabel(pm.getApplicationInfo(e.packageName, 0)).toString();
        } catch (PackageManager.NameNotFoundException | RuntimeException ex) {
            e.app = e.packageName;
        }
        return e;
    }
}
