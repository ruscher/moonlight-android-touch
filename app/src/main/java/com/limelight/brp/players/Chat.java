package com.limelight.brp.players;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Messages between players and in groups.
 *
 * A message counts as delivered once the other device stored it and said so. A
 * group is kept by the device that made it: members send to that device, which
 * passes messages on to the members it still accepts. Being removed therefore
 * takes effect at once, and members never need to know each other's devices.
 */
final class Chat {
    private static final long CLOCK_TOLERANCE_MS = 2 * 60 * 1000;
    /** Of what waited for a device, sent at once; the next follows when it confirmed the last. */
    private static final int BATCH = 50;
    private static final int MAX_GROUPS = 200;

    interface Post {
        boolean send(String device, JSONObject message);
    }

    interface Listener {
        void conversationChanged(String conversation);

        void arrived(ChatMessage message);
    }

    interface Clock {
        long now();
    }

    interface Me {
        Group.Member now();
    }

    private final Me me;
    private final Store store;
    private final Post post;
    private final Listener listener;
    private final Clock clock;
    /** Device to the message whose confirmation brings the next batch. */
    private final Map<String, ChatMessage> backlog = new HashMap<>();
    /** Group and device asked since this program started. */
    private final Set<String> invitations = new HashSet<>();

    Chat(Me me, Store store, Post post, Listener listener, Clock clock) {
        this.me = me;
        this.store = store;
        this.post = post;
        this.listener = listener;
        this.clock = clock;
    }

    private String myId() {
        return me.now().id();
    }

    private boolean mine(Group group) {
        return group.owner().equals(myId());
    }

    private List<String> recipients(String conversation) {
        Group group = store.group(conversation);
        if (group == null) {
            return List.of(conversation);
        }
        return mine(group) ? others(group, "") : List.of(group.owner());
    }

    private List<String> others(Group group, String author) {
        List<String> others = new ArrayList<>();
        for (Group.Member member : group.members()) {
            if (!member.id().equals(myId()) && !member.id().equals(author)) {
                others.add(member.id());
            }
        }
        return others;
    }

    private boolean anyQueueFull(List<String> devices) {
        for (String device : devices) {
            if (store.queueFull(device)) {
                return true;
            }
        }
        return false;
    }

    // Sending

    /** Sends {@code text}; false when there is nothing to send or nobody to send it to. */
    boolean write(String conversation, String text, String replyTo) {
        text = Protocol.cleanText(text);
        Group group = store.group(conversation);
        Player player = store.player(conversation);
        if (text.isEmpty() || (group == null ? player == null || player.blocked() : !group.state().equals(Group.JOINED))) {
            return false;
        }
        List<String> recipients = recipients(conversation);
        String state = recipients.isEmpty() ? Store.DELIVERED : Store.WAITING;
        if (anyQueueFull(recipients)) {
            state = Store.FAILED;
            recipients = List.of();
        }
        long now = clock.now();
        ChatMessage message = store.addMessage(new ChatMessage(0, conversation, Players.newId(), "", "", text, now, now, replyTo, state), recipients);
        if (message == null) {
            return false;
        }
        for (String device : recipients) {
            deliverInTurn(device, message);
        }
        listener.conversationChanged(conversation);
        return true;
    }

    void writeAgain(long seq) {
        ChatMessage message = store.message(seq);
        if (message == null || !message.state().equals(Store.FAILED) || !message.author().isEmpty()) {
            return;
        }
        List<String> recipients = recipients(message.conversation());
        if (anyQueueFull(recipients)) {
            return;
        }
        store.retry(seq, recipients);
        for (String device : recipients) {
            deliver(device, message.withState(Store.WAITING));
        }
        listener.conversationChanged(message.conversation());
    }

    /** Sends a new message now, or with what still waits before it. */
    private void deliverInTurn(String device, ChatMessage message) {
        if (!backlog.containsKey(device)) {
            deliver(device, message);
        }
    }

    private void deliver(String device, ChatMessage message) {
        boolean inGroup = !message.conversation().equals(device);
        Group group = inGroup ? store.group(message.conversation()) : null;
        JSONObject wire = Protocol.of("msg", "id", message.id(), "conv", inGroup ? message.conversation() : "direct", "text", message.text(), "at", message.at());
        if (!message.replyTo().isEmpty()) {
            Protocol.put(wire, "re", message.replyTo());
        }
        if (group != null && mine(group)) {
            Group.Member author = me.now();
            if (!message.author().isEmpty()) {
                Group.Member known = group.member(message.author());
                author = new Group.Member(message.author(), message.authorName(), known != null ? known.device() : "");
            }
            Protocol.put(wire, "from", author.json());
        }
        if (post.send(device, wire) && message.state().equals(Store.WAITING) && message.author().isEmpty()) {
            store.setState(message.seq(), Store.SENT);
        }
    }

    private static JSONObject announcement(Group group) {
        return Protocol.of("group", "id", group.id(), "name", group.name(), "rev", group.rev(), "members", group.membersJson());
    }

    /** {@code device} is back: groups first, so that it accepts the messages after them. */
    void online(String device) {
        for (Group group : store.groups()) {
            if (mine(group) && group.member(device) != null) {
                post.send(device, announcement(group));
            } else if (mine(group) && invitations.contains(group.id() + device)) {
                post.send(device, Protocol.of("group.invite", "id", group.id(), "name", group.name()));
            } else if (group.owner().equals(device) && group.state().equals(Group.JOINING)) {
                post.send(device, Protocol.of("group.join", "id", group.id()));
            }
        }
        deliverQueued(device, 0);
    }

    private void deliverQueued(String device, long after) {
        List<ChatMessage> batch = store.queued(device, after, BATCH);
        if (batch.size() == BATCH) {
            backlog.put(device, batch.get(BATCH - 1));
        } else {
            backlog.remove(device);
        }
        Set<String> conversations = new HashSet<>();
        for (ChatMessage message : batch) {
            deliver(device, message);
            conversations.add(message.conversation());
        }
        for (String conversation : conversations) {
            listener.conversationChanged(conversation);
        }
    }

    // Receiving

    void said(String device, JSONObject message) {
        switch (message.optString("t")) {
            case "msg" -> message(device, message);
            case "msg.ok" -> {
                JSONArray ids = message.optJSONArray("ids");
                for (int i = 0; i < ids.length(); i++) {
                    settled(device, ids.optString(i), Store.DELIVERED);
                    goOn(device, ids.optString(i));
                }
            }
            case "msg.no" -> {
                for (String conversation : settled(device, message.optString("id"), Store.FAILED)) {
                    ended(device, conversation);
                }
                goOn(device, message.optString("id"));
            }
            case "group.invite" -> invited(device, message);
            case "group" -> groupChanged(device, message);
            case "group.gone" -> ended(device, message.optString("id"));
            case "group.join" -> answered(device, message.optString("id"), true);
            case "group.leave" -> answered(device, message.optString("id"), false);
            default -> {
            }
        }
    }

    /** {@code owner} closed the group or removed this device: what was said stays readable until the person deletes it. */
    private void ended(String owner, String id) {
        Group group = store.group(id);
        if (group == null || !group.owner().equals(owner)) {
            return;
        }
        if (group.state().equals(Group.INVITED)) {
            store.removeGroup(id);
        } else {
            store.stopDelivery(owner, id);
            store.saveGroup(group.withState(Group.ENDED));
        }
        listener.conversationChanged(id);
    }

    /** The conversations whose messages reached {@code state}. */
    private List<String> settled(String device, String item, String state) {
        List<String> conversations = new ArrayList<>();
        for (long seq : store.delivered(device, item)) {
            ChatMessage message = store.message(seq);
            if (message == null || !message.author().isEmpty()) {
                continue;
            }
            if (state.equals(Store.FAILED) || !store.stillQueued(seq)) {
                store.setState(seq, state);
            }
            conversations.add(message.conversation());
            listener.conversationChanged(message.conversation());
        }
        return conversations;
    }

    private void goOn(String device, String answered) {
        ChatMessage last = backlog.get(device);
        if (last != null && last.id().equals(answered)) {
            deliverQueued(device, last.seq());
        }
    }

    private void accept(String device, String id) {
        post.send(device, Protocol.of("msg.ok", "ids", new JSONArray(Collections.singletonList(id))));
    }

    private void message(String device, JSONObject message) {
        Player player = store.player(device);
        if (player == null) {
            return;
        }
        String id = message.optString("id");
        String author = device, name = player.name(), conversation = device;
        Collection<String> others = List.of();
        if (!message.optString("conv").equals("direct")) {
            Group group = store.group(message.optString("conv"));
            if (group == null || !group.state().equals(Group.JOINED) || !(group.owner().equals(device) || mine(group) && group.member(device) != null)) {
                post.send(device, Protocol.of("msg.no", "id", id, "reason", "not-member"));
                return;
            }
            conversation = group.id();
            JSONObject from = message.optJSONObject("from");
            if (group.owner().equals(device) && from != null) {
                author = from.optString("id");
                name = Protocol.cleanName(from.optString("name"));
            }
            others = mine(group) ? others(group, author) : others;
        }
        if (author.equals(myId())) {
            accept(device, id);
            return;
        }
        long now = clock.now();
        long at = message.optLong("at") <= now + CLOCK_TOLERANCE_MS ? message.optLong("at") : now;
        String text = Protocol.cleanText(message.optString("text"));
        ChatMessage stored = text.isEmpty() ? null : store.addMessage(
                new ChatMessage(0, conversation, id, author, name, text, at, now, message.optString("re"), Store.UNREAD), others);
        accept(device, id);
        if (stored == null) {
            return;
        }
        for (String other : others) {
            deliverInTurn(other, stored);
        }
        listener.conversationChanged(conversation);
        listener.arrived(stored);
    }

    // Groups

    Group createGroup(String name) {
        name = Protocol.cleanName(name);
        if (name.isEmpty()) {
            return null;
        }
        Group group = new Group(Players.newId(), name, myId(), 1, Group.JOINED, List.of(me.now()));
        store.saveGroup(group);
        listener.conversationChanged(group.id());
        return group;
    }

    /** Asks {@code player} to join, now or when it is back; it becomes a member when it accepts. */
    void inviteToGroup(String id, Player player) {
        Group group = store.group(id);
        if (group == null || !mine(group) || player.blocked() || group.member(player.id()) != null || group.members().size() >= Protocol.MAX_MEMBERS) {
            return;
        }
        invitations.add(id + player.id());
        post.send(player.id(), Protocol.of("group.invite", "id", id, "name", group.name()));
    }

    private void answered(String device, String id, boolean joined) {
        Group group = store.group(id);
        Player player = store.player(device);
        if (group == null || !mine(group) || player == null) {
            return;
        }
        if (joined && group.member(device) == null) {
            if (!invitations.contains(id + device) || group.members().size() >= Protocol.MAX_MEMBERS) {
                post.send(device, Protocol.of("group.gone", "id", id));
                return;
            }
            List<Group.Member> members = new ArrayList<>(group.members());
            members.add(new Group.Member(device, player.name(), player.device()));
            changeMembers(group, members);
        } else if (!joined && group.member(device) != null) {
            removeMember(id, device);
        }
        invitations.remove(id + device);
    }

    private void changeMembers(Group group, List<Group.Member> members) {
        Group changed = group.withMembers(members);
        store.saveGroup(changed);
        for (String device : others(changed, "")) {
            post.send(device, announcement(changed));
        }
        listener.conversationChanged(group.id());
    }

    void removeMember(String id, String device) {
        Group group = store.group(id);
        if (group == null || !mine(group) || device.equals(myId())) {
            return;
        }
        store.stopDelivery(device, id);
        post.send(device, Protocol.of("group.gone", "id", id));
        List<Group.Member> members = new ArrayList<>(group.members());
        members.removeIf(member -> member.id().equals(device));
        changeMembers(group, members);
    }

    /** Leaves it, or ends it for everyone when this device keeps it. */
    void leaveGroup(String id) {
        Group group = store.group(id);
        if (group == null) {
            return;
        }
        if (mine(group)) {
            for (String device : others(group, "")) {
                post.send(device, Protocol.of("group.gone", "id", id));
            }
        } else if (!group.state().equals(Group.ENDED)) {
            post.send(group.owner(), Protocol.of("group.leave", "id", id));
        }
        store.removeGroup(id);
        listener.conversationChanged(id);
    }

    private void invited(String device, JSONObject message) {
        String id = message.optString("id");
        if (store.group(id) == null && store.groups().size() < MAX_GROUPS) {
            String name = Protocol.cleanName(message.optString("name"));
            store.saveGroup(new Group(id, name.isEmpty() ? "?" : name, device, 0, Group.INVITED, List.of()));
            listener.conversationChanged(id);
        }
    }

    void answerInvitation(String id, boolean accept) {
        Group group = store.group(id);
        if (group == null || !group.state().equals(Group.INVITED)) {
            return;
        }
        post.send(group.owner(), Protocol.of(accept ? "group.join" : "group.leave", "id", id));
        if (accept) {
            store.saveGroup(group.withState(Group.JOINING));
        } else {
            store.removeGroup(id);
        }
        listener.conversationChanged(id);
    }

    private void groupChanged(String device, JSONObject message) {
        String id = message.optString("id");
        Group group = store.group(id);
        if (group == null) {
            post.send(device, Protocol.of("group.leave", "id", id)); // left while that device was away
            return;
        }
        long rev = message.optLong("rev");
        if (!group.owner().equals(device) || group.state().equals(Group.INVITED) || group.state().equals(Group.ENDED) || rev <= group.rev()) {
            return;
        }
        String name = Protocol.cleanName(message.optString("name"));
        store.saveGroup(new Group(id, name.isEmpty() ? "?" : name, device, rev, Group.JOINED, Group.members(message.optJSONArray("members"))));
        listener.conversationChanged(id);
    }
}
