package com.termux.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

public final class AgentConversations {

    public static final class Item {
        public String type = "";
        public String content = "";
        public String reasoning = "";
        /** How long the reasoning took, for "Thought for 12s" (0 when unknown). */
        public long thoughtMs;
        public String name = "";
        public String detail = "";
        public String output = "";
        public String result = "";
        public String status = "";
        /** Tool items: the call id and raw JSON arguments, so history can replay the real call. */
        public String callId = "";
        public String args = "";
        /** User messages: paths of attached files (under ~/attachments). */
        public final List<String> attachments = new ArrayList<>();
        /** Tool items: images the tool showed the model (JPEGs in {@link #seenImagesDir}). */
        public final List<String> images = new ArrayList<>();
    }

    public static final class Conversation {
        public static final String MODE_ASK = "ask";
        public static final String MODE_FREE = "free";

        public final String id;
        public String title = "";
        public long createdAt;
        public long updatedAt;
        public String permissionMode = MODE_ASK;
        /** Absolute working directory for tools; empty means the default. */
        public String workDir = "";
        public final List<Item> items = new ArrayList<>();

        public Conversation(String id) {
            this.id = id;
            long now = System.currentTimeMillis();
            this.createdAt = now;
            this.updatedAt = now;
        }
    }

    private AgentConversations() {
    }

    /** The chat screen, while it is open: it holds the conversations and writes them. */
    public interface Owner {
        /** Called on any thread. */
        void add(Conversation conversation);

        void remove(String id);
    }

    private static volatile Owner sOwner;

    public static void setOwner(Owner owner) {
        sOwner = owner;
    }

    public static void clearOwner(Owner owner) {
        if (sOwner == owner) {
            sOwner = null;
        }
    }

    /** Adds a conversation made outside the chat screen (a routine's run). */
    public static void addFromBackground(Context context, Conversation conversation) {
        Owner owner = sOwner;
        if (owner != null) {
            owner.add(conversation);
            return;
        }
        synchronized (AgentConversations.class) {
            List<Conversation> all = load(context);
            all.add(0, conversation);
            writeNow(context, all);
        }
    }

    /** Removes a conversation from outside the chat screen. */
    public static void removeFromBackground(Context context, String id) {
        Owner owner = sOwner;
        if (owner != null) {
            owner.remove(id);
            return;
        }
        synchronized (AgentConversations.class) {
            List<Conversation> all = load(context);
            if (all.removeIf(c -> c.id.equals(id))) {
                writeNow(context, all);
            }
        }
    }

    private static void writeNow(Context context, List<Conversation> conversations) {
        try {
            JSONObject root = new JSONObject();
            JSONArray array = new JSONArray();
            for (Conversation conversation : conversations) {
                array.put(toJson(conversation));
            }
            root.put("version", 1);
            root.put("conversations", array);
            final String json = root.toString();
            final File file = fileFor(context);
            // Through the writer, so it cannot land between another save's steps; wait for it.
            WRITER.submit(() -> write(file, json)).get(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (JSONException | java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            android.util.Log.w("AgentConversations", "could not save", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static Conversation create() {
        return new Conversation(UUID.randomUUID().toString());
    }

    public static List<Conversation> load(Context context) {
        List<Conversation> result = new ArrayList<>();
        File file = fileFor(context);
        if (!file.exists()) {
            return result;
        }
        try (FileInputStream in = new FileInputStream(file)) {
            // Decode once at the end: decoding per chunk corrupts multi-byte characters that
            // straddle a chunk boundary.
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream((int) file.length());
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                bytes.write(buffer, 0, read);
            }
            JSONObject root = new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
            JSONArray array = root.optJSONArray("conversations");
            if (array != null) {
                for (int i = 0; i < array.length(); i++) {
                    Conversation conversation = parseConversation(array.optJSONObject(i));
                    if (conversation != null) {
                        result.add(conversation);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        result.sort(Comparator.comparingLong((Conversation c) -> c.updatedAt).reversed());
        return result;
    }

    private static final java.util.concurrent.ExecutorService WRITER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "agent-conversations-writer");
                t.setDaemon(true);
                return t;
            });

    /**
     * Serializes on the calling thread (the lists are only mutated on the main thread) and writes
     * the file on a background thread, so the UI does not block on disk I/O.
     */
    public static void save(Context context, List<Conversation> conversations) {
        final String json;
        try {
            JSONObject root = new JSONObject();
            JSONArray array = new JSONArray();
            for (Conversation conversation : conversations) {
                array.put(toJson(conversation));
            }
            root.put("version", 1);
            root.put("conversations", array);
            json = root.toString();
        } catch (JSONException e) {
            return;
        }
        final File file = fileFor(context);
        WRITER.execute(() -> write(file, json));
    }

    private static void write(File file, String json) {
        try {
            File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(json.getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(file)) {
                file.delete();
                tmp.renameTo(file);
            }
        } catch (Exception ignored) {
        }
    }

    /** Where copies of the images tools showed the model are kept, for the chat's thumbnails. */
    public static File seenImagesDir(Context context) {
        return new File(context.getFilesDir(), "agent_seen");
    }

    /** Saves a data: URL image as a JPEG (longest edge at most 1280px); its path, or null. */
    public static String saveSeenImage(Context context, String dataUrl) {
        int comma = dataUrl == null ? -1 : dataUrl.indexOf(',');
        if (comma < 0 || !dataUrl.startsWith("data:")) {
            return null;
        }
        try {
            byte[] bytes = android.util.Base64.decode(dataUrl.substring(comma + 1), android.util.Base64.DEFAULT);
            android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
            opts.inSampleSize = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / (opts.inSampleSize * 2) >= 1280) {
                opts.inSampleSize *= 2;
            }
            android.graphics.Bitmap bitmap = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
            if (bitmap == null) {
                return null;
            }
            int edge = Math.max(bitmap.getWidth(), bitmap.getHeight());
            if (edge > 1280) {
                float scale = 1280f / edge;
                android.graphics.Bitmap scaled = android.graphics.Bitmap.createScaledBitmap(bitmap,
                        Math.max(1, Math.round(bitmap.getWidth() * scale)), Math.max(1, Math.round(bitmap.getHeight() * scale)), true);
                bitmap.recycle();
                bitmap = scaled;
            }
            if (bitmap.hasAlpha()) {
                android.graphics.Bitmap flat = android.graphics.Bitmap.createBitmap(bitmap.getWidth(), bitmap.getHeight(),
                        android.graphics.Bitmap.Config.ARGB_8888);
                android.graphics.Canvas canvas = new android.graphics.Canvas(flat);
                canvas.drawColor(android.graphics.Color.WHITE);
                canvas.drawBitmap(bitmap, 0, 0, null);
                bitmap.recycle();
                bitmap = flat;
            }
            File dir = seenImagesDir(context);
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return null;
            }
            File file = new File(dir, UUID.randomUUID().toString() + ".jpg");
            try (FileOutputStream out = new FileOutputStream(file)) {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, out);
            } finally {
                bitmap.recycle();
            }
            return file.getAbsolutePath();
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }

    /** The saved images the conversations refer to (call on the thread that changes them). */
    public static java.util.Set<String> seenImages(List<Conversation> conversations) {
        java.util.Set<String> used = new java.util.HashSet<>();
        for (Conversation c : conversations) {
            for (Item item : c.items) {
                used.addAll(item.images);
            }
        }
        return used;
    }

    /**
     * Deletes saved images no conversation refers to any more (deleted conversations, rolled
     * back messages). Only files older than a day, so a running reply's new images are safe.
     */
    public static void pruneSeenImages(Context context, java.util.Set<String> used) {
        File[] files = seenImagesDir(context).listFiles();
        if (files == null || files.length == 0) {
            return;
        }
        long cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000;
        for (File f : files) {
            if (!used.contains(f.getAbsolutePath()) && f.lastModified() < cutoff) {
                f.delete();
            }
        }
    }

    private static File fileFor(Context context) {
        return new File(context.getFilesDir(), "agent_conversations.json");
    }

    private static Conversation parseConversation(JSONObject object) {
        if (object == null) {
            return null;
        }
        String id = object.optString("id", "");
        if (id.isEmpty()) {
            return null;
        }
        Conversation conversation = new Conversation(id);
        conversation.title = object.optString("title", "");
        conversation.createdAt = object.optLong("createdAt", System.currentTimeMillis());
        conversation.updatedAt = object.optLong("updatedAt", conversation.createdAt);
        String mode = object.optString("permissionMode", Conversation.MODE_ASK);
        conversation.permissionMode = Conversation.MODE_FREE.equals(mode) ? Conversation.MODE_FREE : Conversation.MODE_ASK;
        conversation.workDir = object.optString("workDir", "");
        JSONArray items = object.optJSONArray("items");
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                Item item = parseItem(items.optJSONObject(i));
                if (item != null) {
                    conversation.items.add(item);
                }
            }
        }
        return conversation;
    }

    private static JSONObject toJson(Conversation conversation) throws JSONException {
        JSONObject object = new JSONObject();
        object.put("id", conversation.id);
        object.put("title", conversation.title);
        object.put("createdAt", conversation.createdAt);
        object.put("updatedAt", conversation.updatedAt);
        if (!Conversation.MODE_ASK.equals(conversation.permissionMode)) {
            object.put("permissionMode", conversation.permissionMode);
        }
        if (!conversation.workDir.isEmpty()) {
            object.put("workDir", conversation.workDir);
        }
        JSONArray items = new JSONArray();
        for (Item item : conversation.items) {
            items.put(toJson(item));
        }
        object.put("items", items);
        return object;
    }

    private static Item parseItem(JSONObject object) {
        if (object == null) {
            return null;
        }
        Item item = new Item();
        item.type = object.optString("type", "");
        if (item.type.isEmpty()) {
            return null;
        }
        item.content = object.optString("content", "");
        item.reasoning = object.optString("reasoning", "");
        item.thoughtMs = object.optLong("thoughtMs", 0);
        item.name = object.optString("name", "");
        item.detail = object.optString("detail", "");
        item.output = object.optString("output", "");
        item.result = object.optString("result", "");
        item.status = object.optString("status", "");
        item.callId = object.optString("call_id", "");
        item.args = object.optString("args", "");
        org.json.JSONArray images = object.optJSONArray("images");
        if (images != null) {
            for (int i = 0; i < images.length(); i++) {
                String path = images.optString(i, "");
                if (!path.isEmpty()) {
                    item.images.add(path);
                }
            }
        }
        org.json.JSONArray attachments = object.optJSONArray("attachments");
        if (attachments != null) {
            for (int i = 0; i < attachments.length(); i++) {
                String path = attachments.optString(i, "");
                if (!path.isEmpty()) {
                    item.attachments.add(path);
                }
            }
        }
        return item;
    }

    private static JSONObject toJson(Item item) throws JSONException {
        JSONObject object = new JSONObject();
        object.put("type", item.type);
        if (!item.content.isEmpty()) {
            object.put("content", item.content);
        }
        if (!item.images.isEmpty()) {
            object.put("images", new org.json.JSONArray(item.images));
        }
        if (!item.attachments.isEmpty()) {
            object.put("attachments", new org.json.JSONArray(item.attachments));
        }
        if (!item.reasoning.isEmpty()) {
            object.put("reasoning", item.reasoning);
        }
        if (item.thoughtMs > 0) {
            object.put("thoughtMs", item.thoughtMs);
        }
        if (!item.name.isEmpty()) {
            object.put("name", item.name);
        }
        if (!item.detail.isEmpty()) {
            object.put("detail", item.detail);
        }
        if (!item.output.isEmpty()) {
            object.put("output", item.output);
        }
        if (!item.result.isEmpty()) {
            object.put("result", item.result);
        }
        if (!item.status.isEmpty()) {
            object.put("status", item.status);
        }
        if (!item.callId.isEmpty()) {
            object.put("call_id", item.callId);
        }
        if (!item.args.isEmpty()) {
            object.put("args", item.args);
        }
        return object;
    }
}
