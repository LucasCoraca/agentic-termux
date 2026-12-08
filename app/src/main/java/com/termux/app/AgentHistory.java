package com.termux.app;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import com.termux.agent.core.message.Message;
import com.termux.agent.core.message.ToolCall;
import com.termux.agent.core.session.Session;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Rebuilds a conversation's model history from what the chat saved on disk. The service keeps
 * sessions in memory only, so after the process is killed or the app is updated, resuming a
 * conversation would otherwise start the model from nothing while the screen still shows the
 * old messages.
 *
 * <p>Tool activity is replayed as real tool calls followed by their results, the same shape the
 * live session has. (Replaying it as text inside the assistant turn taught models to "call"
 * tools by writing a fake transcript instead.) Every call gets a result, so no dangling pairs.
 */
public final class AgentHistory {

    private static final String TAG = "AgentHistory";
    /** Tool output kept per call; the full text is in the chat, the model needs the gist. */
    private static final int MAX_TOOL_RESULT = 2000;
    /** Only the newest image messages get their pictures back; older ones keep the paths. */
    private static final int MAX_IMAGE_MESSAGES = 3;

    private AgentHistory() {
    }

    /** Fills {@code session} from the saved conversation {@code id}. Returns messages restored. */
    public static int restore(Context context, String id, Session session) {
        if (TextUtils.isEmpty(id)) {
            return 0;
        }
        AgentConversations.Conversation conversation = null;
        for (AgentConversations.Conversation c : AgentConversations.load(context)) {
            if (id.equals(c.id)) {
                conversation = c;
                break;
            }
        }
        if (conversation == null || conversation.items.isEmpty()) {
            return 0;
        }
        List<AgentConversations.Item> items = conversation.items;

        // A finished compaction replaces everything before it with its summary.
        int start = 0;
        String summary = "";
        for (int i = items.size() - 1; i >= 0; i--) {
            AgentConversations.Item item = items.get(i);
            if ("compaction".equals(item.type) && "done".equals(item.status) && !TextUtils.isEmpty(item.content)) {
                start = i + 1;
                summary = item.content;
                break;
            }
        }

        // Which user messages get their images re-attached (the newest few).
        List<Integer> withImages = new ArrayList<>();
        for (int i = items.size() - 1; i >= start && withImages.size() < MAX_IMAGE_MESSAGES; i--) {
            AgentConversations.Item item = items.get(i);
            if ("user".equals(item.type) && hasImage(item.attachments)) {
                withImages.add(i);
            }
        }

        List<Message> messages = new ArrayList<>();
        Turn turn = new Turn();
        for (int i = start; i < items.size(); i++) {
            AgentConversations.Item item = items.get(i);
            switch (item.type) {
                case "user": {
                    turn.flush(messages);
                    List<AgentAttachments.Attachment> attachments = new ArrayList<>();
                    List<String> images = new ArrayList<>();
                    for (String path : item.attachments) {
                        attachments.add(AgentAttachments.fromPath(path));
                        if (withImages.contains(i) && AgentAttachments.isImagePath(path) && new File(path).isFile()) {
                            try {
                                images.add(AgentAttachments.dataUrl(path));
                            } catch (Exception | OutOfMemoryError e) {
                                Log.w(TAG, "image not restored: " + path, e);
                            }
                        }
                    }
                    String text = AgentAttachments.withBlock(item.content, attachments);
                    if (!TextUtils.isEmpty(text) || !images.isEmpty()) {
                        messages.add(images.isEmpty() ? Message.user(text) : Message.user(text, images));
                    }
                    break;
                }
                case "assistant":
                    if (!TextUtils.isEmpty(item.content)) {
                        // Text after tool results starts the model's next message.
                        if (!turn.calls.isEmpty()) {
                            turn.flush(messages);
                        }
                        separate(turn.text).append(item.content.trim());
                    }
                    break;
                case "tool": {
                    if (TextUtils.isEmpty(item.name)) {
                        break;
                    }
                    String callId = !TextUtils.isEmpty(item.callId) ? item.callId : "restored_" + i;
                    String result = !TextUtils.isEmpty(item.result) ? item.result : item.output;
                    String r = TextUtils.isEmpty(result) ? "(no result: the run was interrupted)" : result.trim();
                    if (r.length() > MAX_TOOL_RESULT) {
                        r = r.substring(0, MAX_TOOL_RESULT) + "\n… (" + (r.length() - MAX_TOOL_RESULT) + " more characters)";
                    }
                    String args = item.args;
                    if (TextUtils.isEmpty(args) && !TextUtils.isEmpty(item.detail)) {
                        // Saved before raw arguments were kept: show what was run with the result.
                        r = oneLine(item.detail) + "\n" + r;
                    }
                    turn.calls.add(new ToolCall(callId, item.name, args));
                    turn.results.add(Message.toolResult(callId, r));
                    break;
                }
                default:
                    // Compaction cards, errors and status rows are UI only.
                    break;
            }
        }
        turn.flush(messages);
        if (messages.isEmpty() && summary.isEmpty()) {
            return 0;
        }
        session.compact(summary, messages);
        Log.d(TAG, "restored " + messages.size() + " messages" + (summary.isEmpty() ? "" : " + summary")
                + " for conversation " + id);
        return messages.size();
    }

    private static boolean hasImage(List<String> paths) {
        for (String p : paths) {
            if (AgentAttachments.isImagePath(p)) {
                return true;
            }
        }
        return false;
    }

    private static StringBuilder separate(StringBuilder b) {
        if (b.length() > 0 && b.charAt(b.length() - 1) != ' ') {
            b.append("\n\n");
        }
        return b;
    }

    private static String oneLine(String s) {
        String t = s.replace('\n', ' ').trim();
        return t.length() > 300 ? t.substring(0, 300) + "…" : t;
    }

    /** One model message being rebuilt: its text, the tools it called, and their results. */
    private static final class Turn {
        final StringBuilder text = new StringBuilder();
        final List<ToolCall> calls = new ArrayList<>();
        final List<Message> results = new ArrayList<>();

        void flush(List<Message> out) {
            if (text.length() > 0 || !calls.isEmpty()) {
                out.add(Message.assistant(text.toString(), new ArrayList<>(calls)));
                out.addAll(results);
            }
            text.setLength(0);
            calls.clear();
            results.clear();
        }
    }
}
