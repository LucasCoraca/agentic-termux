package com.termux.app;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.UiModeManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import androidx.core.app.NotificationCompat;
import androidx.core.app.Person;
import androidx.core.app.RemoteInput;
import androidx.core.content.ContextCompat;

import com.termux.R;
import com.termux.app.activities.AgentActivity;

import java.util.ArrayList;
import java.util.List;

/**
 * Talking to the agent from a car. Android Auto shows an app's conversation notifications on
 * the car's screen, reads them aloud and takes a spoken answer, so what the agent says is posted
 * as a conversation that can be answered. An answer is the user's next message. When the phone
 * connects to a car a first message is posted, so there is something to answer.
 */
public final class AgentCar {

    /** Setting: post the first message when a car connects. */
    public static final String PREF_GREET = "car_greeting";

    static final String ACTION_REPLY = "com.termux.agent.NOTIFICATION_REPLY";
    static final String ACTION_READ = "com.termux.agent.NOTIFICATION_READ";
    static final String EXTRA_REPLY_TEXT = "com.termux.agent.REPLY_TEXT";
    private static final String KEY_REPLY = "reply";
    /** What the car's part of Android Auto tells apps (androidx.car.app's CarConnection). */
    private static final String CAR_AUTHORITY = "androidx.car.app.connection";
    private static final String CAR_CHANGED = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED";
    private static final String CAR_STATE = "CarConnectionState";
    private static final int MAX_THREAD = 8;

    private static final class Line {
        final String text;
        final long time;
        final boolean fromUser;

        Line(String text, boolean fromUser) {
            this.text = text;
            this.time = System.currentTimeMillis();
            this.fromUser = fromUser;
        }
    }

    private static final Object sLock = new Object();
    private static final List<Line> sThread = new ArrayList<>();
    private static String sThreadId;
    private static String sSender = "";
    private static String sAbout = "";
    private static boolean sGreetingShown;
    private static volatile boolean sConnected;
    private static boolean sStarted;
    private static final Handler sHandler = new Handler(Looper.getMainLooper());

    private AgentCar() {
    }

    /** True while the phone is showing on a car's screen. */
    public static boolean connected() {
        return sConnected;
    }

    /** Starts watching for a car. Called when the app's process starts. */
    public static void start(Context context) {
        final Context app = context.getApplicationContext();
        synchronized (sLock) {
            if (sStarted) {
                return;
            }
            sStarted = true;
        }
        IntentFilter filter = new IntentFilter(CAR_CHANGED);
        filter.addAction(UiModeManager.ACTION_ENTER_CAR_MODE);
        filter.addAction(UiModeManager.ACTION_EXIT_CAR_MODE);
        try {
            ContextCompat.registerReceiver(app, new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    check(app);
                }
            }, filter, ContextCompat.RECEIVER_EXPORTED);
        } catch (RuntimeException e) {
            android.util.Log.w("AgentCar", "cannot watch for a car", e);
        }
        check(app);
    }

    /** Looks whether a car is connected now, and greets it if that is new. */
    static void check(final Context app) {
        new Thread(() -> {
            boolean now = query(app);
            boolean changed;
            synchronized (sLock) {
                changed = now != sConnected;
                sConnected = now;
            }
            if (!changed) {
                return;
            }
            if (now) {
                if (AgentPrefs.get(app).getBoolean(PREF_GREET, true)) {
                    greet(app);
                }
            } else {
                boolean greeting;
                synchronized (sLock) {
                    greeting = sGreetingShown;
                }
                if (greeting) {
                    AgentService.cancelAlert(app); // Nobody answered: nothing to leave behind.
                }
            }
        }, "agent-car").start();
    }

    private static boolean query(Context app) {
        try (Cursor c = app.getContentResolver().query(new Uri.Builder().scheme("content").authority(CAR_AUTHORITY).build(),
                new String[] {CAR_STATE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int column = c.getColumnIndex(CAR_STATE);
                if (column >= 0 && c.getInt(column) != 0) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {
            // No Android Auto on this phone.
        }
        UiModeManager ui = (UiModeManager) app.getSystemService(Context.UI_MODE_SERVICE);
        return ui != null && ui.getCurrentModeType() == Configuration.UI_MODE_TYPE_CAR;
    }

    private static void greet(Context app) {
        synchronized (sLock) {
            if (sThreadId != null && !sGreetingShown) {
                return; // Something of the agent's is already waiting to be read.
            }
        }
        post(app, "", app.getString(R.string.agent_car_sender), "", app.getString(R.string.agent_car_greeting), true);
        synchronized (sLock) {
            sGreetingShown = true;
        }
    }

    /** Forgets the conversation shown in the notification; called when it is taken down. */
    static void cleared() {
        synchronized (sLock) {
            sThread.clear();
            sThreadId = null;
            sGreetingShown = false;
        }
    }

    /**
     * Shows what the agent said as a conversation the user can answer: from the notification, a
     * watch, or by voice in the car.
     *
     * @param sender who is speaking: the agent, or the routine that ran
     * @param about a line saying what it is about, may be empty
     */
    static void post(Context context, String conversationId, String sender, String about, String text, boolean alert) {
        String id = conversationId == null ? "" : conversationId;
        synchronized (sLock) {
            if (!id.equals(sThreadId)) {
                sThread.clear();
                sThreadId = id;
            }
            sGreetingShown = false;
            sSender = TextUtils.isEmpty(sender) ? context.getString(R.string.agent_car_sender) : sender;
            sAbout = about == null ? "" : about;
            sThread.add(new Line(text, false));
            while (sThread.size() > MAX_THREAD) {
                sThread.remove(0);
            }
        }
        show(context, alert);
    }

    /** The user's answer, added to the notification so the system sees it was taken. */
    static void replied(Context context, String conversationId, String text) {
        String id = conversationId == null ? "" : conversationId;
        synchronized (sLock) {
            if (!id.equals(sThreadId)) {
                sThread.clear();
                sThreadId = id;
            }
            sGreetingShown = false;
            sThread.add(new Line(text, true));
        }
        show(context, false);
    }

    /** The notification's conversation moved to another id (a first answer made a new one). */
    static void rename(String from, String to) {
        synchronized (sLock) {
            if (sThreadId != null && sThreadId.equals(from == null ? "" : from)) {
                sThreadId = to;
            }
        }
    }

    private static void show(Context context, boolean alert) {
        Context app = context.getApplicationContext();
        NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        channel(app, nm);
        String id, senderName, about;
        List<Line> lines;
        synchronized (sLock) {
            if (sThreadId == null || sThread.isEmpty()) {
                return;
            }
            id = sThreadId;
            senderName = sSender;
            about = sAbout;
            lines = new ArrayList<>(sThread);
        }
        Person me = new Person.Builder().setName(app.getString(R.string.agent_car_you)).setKey("user").build();
        Person agent = new Person.Builder().setName(senderName).setKey("agent").setBot(true).build();
        NotificationCompat.MessagingStyle style = new NotificationCompat.MessagingStyle(me).setGroupConversation(false);
        String last = "";
        for (Line line : lines) {
            style.addMessage(line.text, line.time, line.fromUser ? null : agent);
            last = line.text;
        }
        int immutable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0;
        // Android Auto writes the spoken answer into the intent, so that one has to stay open to it.
        int mutable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0;
        PendingIntent open = PendingIntent.getActivity(app, 1, new Intent(app, AgentActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(AgentService.EXTRA_CONVERSATION_ID, id),
                PendingIntent.FLAG_UPDATE_CURRENT | immutable);
        PendingIntent reply = PendingIntent.getBroadcast(app, 2, new Intent(app, Receiver.class).setAction(ACTION_REPLY)
                        .putExtra(AgentService.EXTRA_CONVERSATION_ID, id),
                PendingIntent.FLAG_UPDATE_CURRENT | mutable);
        PendingIntent read = PendingIntent.getBroadcast(app, 3, new Intent(app, Receiver.class).setAction(ACTION_READ)
                        .putExtra(AgentService.EXTRA_CONVERSATION_ID, id),
                PendingIntent.FLAG_UPDATE_CURRENT | immutable);
        NotificationCompat.Action replyAction = new NotificationCompat.Action.Builder(
                R.drawable.ic_service_notification, app.getString(R.string.agent_car_reply), reply)
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                .setShowsUserInterface(false)
                .setAllowGeneratedReplies(false)
                .addRemoteInput(new RemoteInput.Builder(KEY_REPLY).setLabel(app.getString(R.string.agent_car_reply_hint)).build())
                .build();
        NotificationCompat.Action readAction = new NotificationCompat.Action.Builder(
                R.drawable.ic_service_notification, app.getString(R.string.agent_car_read), read)
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
                .setShowsUserInterface(false)
                .build();
        NotificationCompat.Builder builder = new NotificationCompat.Builder(app, AgentService.ALERT_CHANNEL_ID)
                .setStyle(style)
                .setContentTitle(senderName)
                .setContentText(last)
                .setSmallIcon(R.drawable.ic_service_notification)
                .setContentIntent(open)
                .setAutoCancel(true)
                .setOnlyAlertOnce(!alert)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .addAction(replyAction)
                .addInvisibleAction(readAction);
        if (!TextUtils.isEmpty(about)) {
            builder.setSubText(about.length() > 40 ? about.substring(0, 40) + "…" : about);
        }
        try {
            nm.notify(AgentService.ALERT_NOTIFICATION_ID, builder.build());
        } catch (RuntimeException e) {
            android.util.Log.w("AgentCar", "notification not posted", e);
        }
    }

    private static void channel(Context app, NotificationManager nm) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationChannel alerts = new NotificationChannel(AgentService.ALERT_CHANNEL_ID,
                app.getString(R.string.agent_notification_alert_channel_name), NotificationManager.IMPORTANCE_HIGH);
        alerts.setDescription(app.getString(R.string.agent_notification_alert_channel_description));
        nm.createNotificationChannel(alerts);
    }

    /** Takes the answer given in the notification, and wakes with Bluetooth to look for a car. */
    public static final class Receiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent == null ? null : intent.getAction();
            final Context app = context.getApplicationContext();
            if (ACTION_REPLY.equals(action)) {
                Bundle results = RemoteInput.getResultsFromIntent(intent);
                CharSequence text = results == null ? null : results.getCharSequence(KEY_REPLY);
                if (TextUtils.isEmpty(text)) {
                    return;
                }
                try {
                    ContextCompat.startForegroundService(app, new Intent(app, AgentService.class)
                            .putExtra(EXTRA_REPLY_TEXT, text.toString())
                            .putExtra(AgentService.EXTRA_CONVERSATION_ID, intent.getStringExtra(AgentService.EXTRA_CONVERSATION_ID)));
                } catch (RuntimeException e) {
                    android.util.Log.w("AgentCar", "answer not delivered", e);
                }
            } else if (ACTION_READ.equals(action)) {
                boolean greeting;
                synchronized (sLock) {
                    greeting = sGreetingShown;
                }
                if (!greeting) {
                    AgentService.cancelAlert(app); // The greeting stays, to be answered later in the drive.
                }
            } else {
                // A Bluetooth device connected, perhaps the car: Android Auto follows within moments.
                start(app);
                for (long delay : new long[] {4_000, 12_000, 30_000, 60_000}) {
                    sHandler.postDelayed(() -> check(app), delay);
                }
            }
        }
    }
}
