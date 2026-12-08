package com.termux.agent.core.mcp;

import java.io.BufferedReader;
import java.io.IOException;

/** Minimal text/event-stream reader. */
final class SseParser {

    interface Handler {
        /** @return false to stop reading. */
        boolean onEvent(String event, String data);
    }

    private SseParser() {
    }

    static void read(BufferedReader in, Handler handler) throws IOException {
        String event = "message";
        StringBuilder data = new StringBuilder();
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isEmpty()) {
                if (data.length() > 0) {
                    if (!handler.onEvent(event, data.toString())) {
                        return;
                    }
                }
                event = "message";
                data.setLength(0);
            } else if (line.startsWith(":")) {
                // comment / keep-alive
            } else if (line.startsWith("event:")) {
                event = line.substring(6).trim();
            } else if (line.startsWith("data:")) {
                if (data.length() > 0) {
                    data.append('\n');
                }
                String d = line.substring(5);
                data.append(d.startsWith(" ") ? d.substring(1) : d);
            }
        }
        if (data.length() > 0) {
            handler.onEvent(event, data.toString());
        }
    }
}
