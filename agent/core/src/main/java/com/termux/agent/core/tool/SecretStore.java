package com.termux.agent.core.tool;

import java.util.Map;

/**
 * Where the user's passwords, tokens and other private values are kept. The agent names them; it
 * is never given a value. See {@link Secrets}.
 */
public interface SecretStore {

    /**
     * Every saved secret: its name and the description saved with it (which site, service or
     * account it is for; may be empty). The agent finds a saved secret by it.
     */
    Map<String, String> list();

    /** The value, or null if there is no secret with that name. */
    String get(String name);

    /**
     * The login name (user name, e-mail) saved with a secret, or null. It is not private: the
     * agent is told it, so it can type it into the right field.
     */
    default String login(String name) {
        return null;
    }

    /**
     * Asks the user to enter the secret and saves it. Blocks until they do or decline; returns
     * whether it was saved. {@code description} says what the secret is for and is saved with it;
     * {@code reason} is why the agent needs it now. Both are shown to the user. With
     * {@code withLogin} the user is also asked for the account's login name.
     */
    boolean request(String name, String description, String reason, boolean withLogin) throws Exception;
}
