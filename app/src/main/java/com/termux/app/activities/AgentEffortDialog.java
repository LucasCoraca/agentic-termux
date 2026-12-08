package com.termux.app.activities;

import android.app.Activity;
import androidx.appcompat.app.AlertDialog;
import android.content.Context;

import com.termux.R;
import com.termux.app.AgentProviders;

/** Reasoning-effort choice for the active API provider; shared by the chat menu and settings. */
public final class AgentEffortDialog {

    private AgentEffortDialog() {
    }

    public static String label(Context c, String effort) {
        switch (effort) {
            case AgentProviders.EFFORT_OFF: return c.getString(R.string.agent_settings_effort_off);
            case AgentProviders.EFFORT_LOW: return c.getString(R.string.agent_settings_effort_low);
            case AgentProviders.EFFORT_MEDIUM: return c.getString(R.string.agent_settings_effort_medium);
            case AgentProviders.EFFORT_HIGH: return c.getString(R.string.agent_settings_effort_high);
            default: return c.getString(R.string.agent_settings_effort_default);
        }
    }

    /** Short form for the chat header; null for Default (nothing to show). */
    public static String shortLabel(Context c, String effort) {
        switch (effort) {
            case AgentProviders.EFFORT_OFF: return c.getString(R.string.agent_effort_short_off);
            case AgentProviders.EFFORT_LOW: return c.getString(R.string.agent_effort_short_low);
            case AgentProviders.EFFORT_MEDIUM: return c.getString(R.string.agent_effort_short_medium);
            case AgentProviders.EFFORT_HIGH: return c.getString(R.string.agent_effort_short_high);
            default: return null;
        }
    }

    public static void show(Activity activity, Runnable onChanged) {
        AgentProviders.Provider active = AgentProviders.active(activity);
        String current = AgentProviders.effort(activity, active);
        String[] labels = new String[AgentProviders.EFFORTS.length];
        int checked = 0;
        for (int i = 0; i < labels.length; i++) {
            labels[i] = label(activity, AgentProviders.EFFORTS[i]);
            if (AgentProviders.EFFORTS[i].equals(current)) {
                checked = i;
            }
        }
        new AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.agent_settings_effort) + " · " + active.name)
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    AgentProviders.setEffort(activity, active.id, AgentProviders.EFFORTS[which]);
                    d.dismiss();
                    if (onChanged != null) {
                        onChanged.run();
                    }
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }
}
