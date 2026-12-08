package com.termux.agent.core.tool;

public interface CommandOutputListener {

    default void onOutput(String delta) {
    }

    default void onError(String delta) {
    }
}
