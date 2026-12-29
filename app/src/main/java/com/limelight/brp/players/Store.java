package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;

import com.limelight.LimeLog;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The players, the groups and the messages of this device, in the app's private
 * storage and outside its backups. Used by the session's thread only.
 */
@TargetApi(26)
final class Store implements AutoCloseable {
    private static final int SCHEMA = 1;
    /** Messages waiting for one device that is away. */
    static final int MAX_QUEUED = 500;

    private static final String[] TABLES = {
            "CREATE TABLE players(id TEXT PRIMARY KEY, name TEXT NOT NULL, device TEXT NOT NULL, platform TEXT NOT NULL, person TEXT NOT NULL,"
                    + " certificate BLOB NOT NULL, addresses TEXT NOT NULL, blocked INTEGER NOT NULL DEFAULT 0)",
            "CREATE TABLE groups(id TEXT PRIMARY KEY, name TEXT NOT NULL, owner TEXT NOT NULL, rev INTEGER NOT NULL, state TEXT NOT NULL, members TEXT NOT NULL)",
            "CREATE TABLE messages(seq INTEGER PRIMARY KEY AUTOINCREMENT, conversation TEXT NOT NULL, id TEXT NOT NULL, author TEXT NOT NULL, author_name TEXT NOT NULL,"
                    + " text TEXT NOT NULL, at INTEGER NOT NULL, stored INTEGER NOT NULL, reply_to TEXT NOT NULL, state TEXT NOT NULL, UNIQUE(conversation, author, id))",
            "CREATE TABLE outbox(device TEXT NOT NULL, seq INTEGER NOT NULL REFERENCES messages(seq) ON DELETE CASCADE, PRIMARY KEY(device, seq))",
            "CREATE TABLE invitations(group_id TEXT NOT NULL REFERENCES groups(id) ON DELETE CASCADE, device TEXT NOT NULL, PRIMARY KEY(group_id, device))",
            "CREATE TABLE refusals(group_id TEXT NOT NULL, keeper TEXT NOT NULL, PRIMARY KEY(group_id, keeper))",
            "CREATE INDEX messages_by_conversation ON messages(conversation, seq)",
            "CREATE TABLE quiet(conversation TEXT PRIMARY KEY)",
    };

    /** State of a message of this person, then of someone else's. */
    static final String WAITING = "waiting", SENT = "sent", DELIVERED = "delivered", FAILED = "failed", UNREAD = "unread", SEEN = "seen";
    /** Some people of the group have it, others still wait. */
    static final String PARTLY = "partly";
    /** Sent, but somebody of the group had no room left in the queue. */
    static final String MISSED = "missed";

    private final SQLiteDatabase db;

    Store(File file) {
        // Android's own answer to a damaged file is to delete it: here it stays, and opening it fails.
        db = SQLiteDatabase.openOrCreateDatabase(file.getPath(), null, damaged -> LimeLog.severe("Players: the file of the conversations is damaged"));
        try {
            prepare();
        } catch (SQLiteException e) {
            db.close();
            throw e;
        }
    }

    /** Leaves a damaged {@code file} under another name, over one from before, for a new one to begin. */
    static void setAside(File file) {
        for (String suffix : new String[]{"", "-wal", "-shm"}) {
            File part = new File(file.getPath() + suffix);
            if (part.exists() && !part.renameTo(new File(file.getPath() + ".damaged" + suffix))) {
                LimeLog.severe("Players: the damaged file could not be set aside");
                return;
            }
        }
    }

    private void prepare() {
        db.setForeignKeyConstraintsEnabled(true);
        db.enableWriteAheadLogging();
        read("PRAGMA synchronous=NORMAL"); // signaling shares this thread, and busy storage must not stall a call
        read("PRAGMA secure_delete=ON");
        if (db.getVersion() > SCHEMA) {
            throw new SQLiteException("the players' file comes from a newer version");
        }
        if (db.getVersion() == 0) {
            together(() -> {
                for (String table : TABLES) {
                    db.execSQL(table);
                }
                db.setVersion(SCHEMA);
            });
        }
    }

    private void read(String pragma) {
        try (Cursor cursor = db.rawQuery(pragma, null)) {
            cursor.moveToFirst();
        }
    }

    @Override
    public void close() {
        db.close();
    }

    /** All of it or nothing. */
    private void together(Runnable work) {
        db.beginTransaction();
        try {
            work.run();
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    // Players

    private static List<String> strings(String json) {
        List<String> strings = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(json);
            for (int i = 0; i < array.length(); i++) {
                strings.add(array.getString(i));
            }
        } catch (JSONException e) {
            throw new SQLiteException("damaged row", e);
        }
        return strings;
    }

    List<Player> players() {
        List<Player> players = new ArrayList<>();
        try (Cursor row = db.rawQuery("SELECT id,name,device,platform,person,certificate,addresses,blocked FROM players ORDER BY name COLLATE NOCASE, device, id", null)) {
            while (row.moveToNext()) {
                players.add(new Player(row.getString(0), row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                        row.getBlob(5), strings(row.getString(6)), row.getInt(7) != 0));
            }
        }
        return players;
    }

    Player player(String device) {
        for (Player player : players()) {
            if (player.id().equals(device)) {
                return player;
            }
        }
        return null;
    }

    void savePlayer(Player player) {
        ContentValues values = new ContentValues();
        values.put("name", player.name());
        values.put("device", player.device());
        values.put("platform", player.platform());
        values.put("person", player.person());
        values.put("addresses", new JSONArray(player.addresses()).toString());
        values.put("blocked", player.blocked() ? 1 : 0);
        if (db.update("players", values, "id=?", new String[]{player.id()}) == 0) {
            values.put("id", player.id());
            values.put("certificate", player.certificate());
            db.insertOrThrow("players", null, values);
        }
    }

    /** Forgets the device, its conversation and the groups it kept. */
    void removePlayer(String device) {
        together(() -> {
            db.execSQL("DELETE FROM players WHERE id=?", new Object[]{device});
            for (Group group : groups()) {
                if (group.owner().equals(device)) {
                    forgetGroup(group.id());
                }
            }
            forgetConversation(device);
            db.execSQL("DELETE FROM outbox WHERE device=?", new Object[]{device});
            db.execSQL("DELETE FROM invitations WHERE device=?", new Object[]{device});
            db.execSQL("DELETE FROM refusals WHERE keeper=?", new Object[]{device});
        });
        emptyLog();
    }

    // Groups

    List<Group> groups() {
        List<Group> groups = new ArrayList<>();
        try (Cursor row = db.rawQuery("SELECT id,name,owner,rev,state,members FROM groups ORDER BY name COLLATE NOCASE, id", null)) {
            while (row.moveToNext()) {
                List<Group.Member> members = new ArrayList<>();
                try {
                    JSONArray array = new JSONArray(row.getString(5));
                    for (int i = 0; i < array.length(); i++) {
                        members.add(Group.Member.of(array.getJSONObject(i)));
                    }
                } catch (JSONException e) {
                    throw new SQLiteException("damaged row", e);
                }
                groups.add(new Group(row.getString(0), row.getString(1), row.getString(2), row.getLong(3), row.getString(4), members));
            }
        }
        return groups;
    }

    Group group(String id) {
        for (Group group : groups()) {
            if (group.id().equals(id)) {
                return group;
            }
        }
        return null;
    }

    void saveGroup(Group group) {
        ContentValues values = new ContentValues();
        values.put("name", group.name());
        values.put("rev", group.rev());
        values.put("state", group.state());
        values.put("members", group.membersJson().toString());
        if (db.update("groups", values, "id=?", new String[]{group.id()}) == 0) {
            values.put("id", group.id());
            values.put("owner", group.owner());
            db.insertOrThrow("groups", null, values);
        }
    }

    /** Remembers that {@code device} may join {@code group}, until it answers. */
    void invite(String group, String device) {
        db.execSQL("INSERT OR IGNORE INTO invitations VALUES(?,?)", new Object[]{group, device});
    }

    boolean invited(String group, String device) {
        return count("SELECT COUNT(*) FROM invitations WHERE group_id=? AND device=?", group, device) > 0;
    }

    void endInvitation(String group, String device) {
        db.execSQL("DELETE FROM invitations WHERE group_id=? AND device=?", new Object[]{group, device});
    }

    /** Remembers that {@code keeper} still has to hear that this device is not in {@code group}. */
    void refuse(String group, String keeper) {
        db.execSQL("INSERT OR IGNORE INTO refusals VALUES(?,?)", new Object[]{group, keeper});
    }

    boolean refused(String group, String keeper) {
        return count("SELECT COUNT(*) FROM refusals WHERE group_id=? AND keeper=?", group, keeper) > 0;
    }

    List<String> refused(String keeper) {
        List<String> groups = new ArrayList<>();
        try (Cursor row = db.rawQuery("SELECT group_id FROM refusals WHERE keeper=?", new String[]{keeper})) {
            while (row.moveToNext()) {
                groups.add(row.getString(0));
            }
        }
        return groups;
    }

    void endRefusal(String group, String keeper) {
        db.delete("refusals", "group_id=? AND keeper=?", new String[]{group, keeper});
    }

    void removeGroup(String group) {
        together(() -> forgetGroup(group));
        emptyLog();
    }

    private void forgetGroup(String group) {
        db.execSQL("DELETE FROM groups WHERE id=?", new Object[]{group});
        forgetConversation(group);
    }

    private void forgetConversation(String conversation) {
        db.execSQL("DELETE FROM messages WHERE conversation=?", new Object[]{conversation});
        db.execSQL("DELETE FROM quiet WHERE conversation=?", new Object[]{conversation});
    }

    // Messages

    private static ChatMessage message(Cursor row) {
        return new ChatMessage(row.getLong(0), row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getString(5),
                row.getLong(6), row.getLong(7), row.getString(8), row.getString(9));
    }

    private List<ChatMessage> messages(String query, String... arguments) {
        List<ChatMessage> messages = new ArrayList<>();
        try (Cursor row = db.rawQuery(query, arguments)) {
            while (row.moveToNext()) {
                messages.add(message(row));
            }
        }
        return messages;
    }

    /** Stores it and queues it for {@code recipients}; null when it is here already. */
    ChatMessage addMessage(ChatMessage message, Collection<String> recipients) {
        ContentValues values = new ContentValues();
        values.put("conversation", message.conversation());
        values.put("id", message.id());
        values.put("author", message.author());
        values.put("author_name", message.authorName());
        values.put("text", message.text());
        values.put("at", message.at());
        values.put("stored", message.stored());
        values.put("reply_to", message.replyTo());
        values.put("state", message.state());
        long[] seq = new long[1];
        together(() -> {
            seq[0] = db.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_IGNORE);
            if (seq[0] > 0) {
                queue(seq[0], recipients);
            }
        });
        return seq[0] > 0 ? message.withSeq(seq[0]) : null;
    }

    private void queue(long seq, Collection<String> recipients) {
        for (String device : recipients) {
            db.execSQL("INSERT OR IGNORE INTO outbox VALUES(?,?)", new Object[]{device, seq});
        }
    }

    /** A page of the conversation, oldest first: the newest ones, or those before {@code before}. */
    List<ChatMessage> messages(String conversation, long before, int limit) {
        String until = Long.toString(before == 0 ? Long.MAX_VALUE : before);
        return messages("SELECT * FROM (SELECT * FROM messages WHERE conversation=? AND seq<CAST(? AS INTEGER) ORDER BY seq DESC LIMIT " + limit + ") ORDER BY seq", conversation, until);
    }

    ChatMessage message(long seq) {
        List<ChatMessage> found = messages("SELECT * FROM messages WHERE seq=" + seq);
        return found.isEmpty() ? null : found.get(0);
    }

    Map<String, ChatMessage> lastMessages() {
        Map<String, ChatMessage> last = new HashMap<>();
        for (ChatMessage message : messages("SELECT * FROM messages WHERE seq IN (SELECT MAX(seq) FROM messages GROUP BY conversation)")) {
            last.put(message.conversation(), message);
        }
        return last;
    }

    Map<String, Integer> unread() {
        Map<String, Integer> unread = new HashMap<>();
        try (Cursor row = db.rawQuery("SELECT conversation, COUNT(*) FROM messages WHERE state='" + UNREAD + "' GROUP BY conversation", null)) {
            while (row.moveToNext()) {
                unread.put(row.getString(0), row.getInt(1));
            }
        }
        return unread;
    }

    boolean markSeen(String conversation) {
        ContentValues seen = new ContentValues();
        seen.put("state", SEEN);
        return db.update("messages", seen, "conversation=? AND state=?", new String[]{conversation, UNREAD}) > 0;
    }

    void setState(long seq, String state) {
        db.execSQL("UPDATE messages SET state=? WHERE seq=?", new Object[]{state, seq});
    }

    // Delivery

    List<ChatMessage> queued(String device, long after, int limit) {
        return messages("SELECT m.* FROM messages m JOIN outbox o ON o.seq=m.seq WHERE o.device=? AND o.seq>? ORDER BY o.seq LIMIT ?", device, Long.toString(after), Integer.toString(limit));
    }

    private long count(String query, String... arguments) {
        try (Cursor row = db.rawQuery(query, arguments)) {
            row.moveToFirst();
            return row.getLong(0);
        }
    }

    boolean queueFull(String device) {
        return count("SELECT COUNT(*) FROM outbox WHERE device=?", device) >= MAX_QUEUED;
    }

    /** {@code device} stored {@code message}: the sequence numbers taken off its queue. */
    List<Long> delivered(String device, String message) {
        List<Long> found = new ArrayList<>();
        try (Cursor row = db.rawQuery("SELECT o.seq FROM outbox o JOIN messages m ON m.seq=o.seq WHERE o.device=? AND m.id=?", new String[]{device, message})) {
            while (row.moveToNext()) {
                found.add(row.getLong(0));
            }
        }
        for (long seq : found) {
            db.execSQL("DELETE FROM outbox WHERE device=? AND seq=?", new Object[]{device, seq});
        }
        return found;
    }

    boolean stillQueued(long seq) {
        return count("SELECT COUNT(*) FROM outbox WHERE seq=" + seq) > 0;
    }

    boolean stillQueued(long seq, String device) {
        return count("SELECT COUNT(*) FROM outbox WHERE device=? AND seq=" + seq, device) > 0;
    }

    void retry(ChatMessage message, Collection<String> recipients) {
        together(() -> {
            queue(message.seq(), recipients);
            setState(message.seq(), message.state());
        });
    }

    /** No longer authorized: nothing more leaves for {@code device}, in one conversation or, with null, in any. The messages it will not get. */
    List<Long> stopDelivery(String device, String conversation) {
        List<Long> stopped = new ArrayList<>();
        for (ChatMessage message : messages("SELECT m.* FROM messages m JOIN outbox o ON o.seq=m.seq WHERE o.device=?", device)) {
            if (conversation == null || conversation.equals(message.conversation())) {
                stopped.add(message.seq());
            }
        }
        together(() -> {
            for (long seq : stopped) {
                db.execSQL("DELETE FROM outbox WHERE device=? AND seq=?", new Object[]{device, seq});
            }
        });
        return stopped;
    }

    // Housekeeping

    void clear(String conversation) {
        db.execSQL("DELETE FROM messages WHERE conversation=?", new Object[]{conversation});
        emptyLog();
    }

    /** What was deleted would stay readable in the write-ahead log until SQLite reuses it. */
    private void emptyLog() {
        read("PRAGMA wal_checkpoint(TRUNCATE)");
    }

    /** Deletes messages stored before {@code before} (milliseconds). */
    int expire(long before) {
        int gone = db.delete("messages", "stored<" + before, null);
        if (gone > 0) {
            emptyLog();
        }
        return gone;
    }

    Set<String> quiet() {
        Set<String> quiet = new HashSet<>();
        try (Cursor row = db.rawQuery("SELECT conversation FROM quiet", null)) {
            while (row.moveToNext()) {
                quiet.add(row.getString(0));
            }
        }
        return quiet;
    }

    void setQuiet(String conversation, boolean quiet) {
        db.execSQL(quiet ? "INSERT OR IGNORE INTO quiet VALUES(?)" : "DELETE FROM quiet WHERE conversation=?", new Object[]{conversation});
    }
}
