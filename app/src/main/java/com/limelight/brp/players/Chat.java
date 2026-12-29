package com.limelight.brp.players;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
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

        void mark(String device, String mark);
    }

    interface Listener {
        void conversationChanged(String conversation);

        void arrived(ChatMessage message);

        /** A message was not sent: too many already wait there. */
        void noRoom(String conversation);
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

    private boolean mayWrite(String conversation) {
        Group group = store.group(conversation);
        Player player = store.player(group != null ? group.owner() : conversation);
        return group != null ? group.state().equals(Group.JOINED) && (player == null || !player.blocked()) : player != null && !player.blocked();
    }

    /** A device that has been away for too long misses what is new; the others do not wait for it. */
    private List<String> withRoom(List<String> devices) {
        List<String> open = new ArrayList<>(devices);
        open.removeIf(store::queueFull);
        return open;
    }

    /** The state a message begins with when only {@code recipients} of the {@code wanted} have room for it. */
    private static String firstState(List<String> wanted, List<String> recipients) {
        if (recipients.size() == wanted.size()) {
            return wanted.isEmpty() ? Store.DELIVERED : Store.WAITING;
        }
        return recipients.isEmpty() ? Store.FAILED : Store.MISSED;
    }

    // Sending

    /** Stores {@code text} for {@link #send}; null when it is empty or too long, or nobody is there to have it. */
    ChatMessage write(String conversation, String text, String replyTo) {
        text = Protocol.cleanText(text);
        if (text.isEmpty() || Protocol.tooLong(text) || !mayWrite(conversation)) {
            return null;
        }
        List<String> wanted = recipients(conversation), recipients = withRoom(wanted);
        String state = firstState(wanted, recipients);
        long now = clock.now();
        ChatMessage message = store.addMessage(new ChatMessage(0, conversation, Players.newId(), "", "", text, now, now, replyTo, state), recipients);
        if (state.equals(Store.FAILED)) {
            listener.noRoom(conversation);
        }
        return message;
    }

    /** Lets a message just written leave; what fails here leaves with the queue. */
    void send(ChatMessage message) {
        try {
            for (String device : recipients(message.conversation())) {
                if (store.stillQueued(message.seq(), device)) {
                    deliverInTurn(device, message);
                }
            }
        } finally {
            listener.conversationChanged(message.conversation());
        }
    }

    void writeAgain(long seq) {
        ChatMessage message = store.message(seq);
        if (message == null || !message.state().equals(Store.FAILED) || !message.author().isEmpty() || !mayWrite(message.conversation())) {
            return;
        }
        List<String> wanted = recipients(message.conversation()), recipients = withRoom(wanted);
        String state = firstState(wanted, recipients);
        if (state.equals(Store.FAILED)) {
            listener.noRoom(message.conversation());
            return;
        }
        message = message.withState(state);
        store.retry(message, recipients);
        for (String device : recipients) {
            deliver(device, message);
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

    /** A device with a new key is in none of the groups of its old one: nothing written there would arrive. */
    void endGroupsWithoutMe() {
        for (Group group : store.groups()) {
            if (group.state().equals(Group.JOINED) && group.member(myId()) == null) {
                for (Group.Member member : group.members()) {
                    stopDelivery(member.id(), group.id());
                }
                stopDelivery(group.owner(), group.id());
                turnedAway(group);
            }
        }
    }

    /** {@code device} is back: groups first, so that it accepts the messages after them. */
    void online(String device) {
        for (Group group : store.groups()) {
            if (mine(group) && group.member(device) != null) {
                post.send(device, announcement(group));
            } else if (mine(group) && store.invited(group.id(), device)) {
                post.send(device, Protocol.of("group.invite", "id", group.id(), "name", group.name()));
            } else if (group.owner().equals(device) && group.state().equals(Group.JOINING)) {
                post.send(device, Protocol.of("group.join", "id", group.id()));
            }
        }
        for (String group : store.refused(device)) {
            tellRefusal(device, group);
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
                    settle(store.delivered(device, ids.optString(i)), true);
                    goOn(device, ids.optString(i));
                }
            }
            case "msg.no" -> {
                for (String conversation : settle(store.delivered(device, message.optString("id")), false)) {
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
        stopDelivery(owner, id);
        turnedAway(group);
    }

    /** Not in the group: what was said while this device was in it stays, a mere invitation does not. */
    private void turnedAway(Group group) {
        if (group.members().isEmpty()) {
            store.removeGroup(group.id());
        } else {
            store.saveGroup(group.withState(Group.ENDED));
        }
        listener.conversationChanged(group.id());
    }

    /** Nothing more leaves for {@code device}, in one conversation or, with null, in any; what waited for it says so. */
    void stopDelivery(String device, String conversation) {
        settle(store.stopDelivery(device, conversation), false);
    }

    /** One device stored these messages, or never will: the conversations of those written here. */
    private Set<String> settle(List<Long> messages, boolean stored) {
        Set<String> conversations = new HashSet<>();
        for (long seq : messages) {
            ChatMessage message = store.message(seq);
            if (message == null || !message.author().isEmpty()) {
                continue;
            }
            // MISSED stays: whoever had no room for it will never get it.
            if (!message.state().equals(Store.MISSED)) {
                boolean reached = stored || message.state().equals(Store.PARTLY);
                if (!store.stillQueued(seq)) {
                    store.setState(seq, reached ? Store.DELIVERED : Store.FAILED);
                } else if (reached) {
                    store.setState(seq, Store.PARTLY);
                }
            }
            conversations.add(message.conversation());
        }
        conversations.forEach(listener::conversationChanged);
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
        List<String> others = List.of();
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
            others = mine(group) ? withRoom(others(group, author)) : others;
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
        store.invite(id, player.id());
        post.send(player.id(), Protocol.of("group.invite", "id", id, "name", group.name()));
    }

    private void answered(String device, String id, boolean joined) {
        Group group = store.group(id);
        Player player = store.player(device);
        if (group == null || !mine(group) || player == null) {
            return;
        }
        if (joined && group.member(device) == null) {
            if (!store.invited(id, device) || group.members().size() >= Protocol.MAX_MEMBERS) {
                post.send(device, Protocol.of("group.gone", "id", id));
                return;
            }
            List<Group.Member> members = new ArrayList<>(group.members());
            members.add(new Group.Member(device, player.name(), player.device()));
            changeMembers(group, members);
        } else if (!joined && group.member(device) != null) {
            removeMember(id, device);
        }
        store.endInvitation(id, device);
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
        stopDelivery(device, id);
        post.send(device, Protocol.of("group.gone", "id", id));
        List<Group.Member> members = new ArrayList<>(group.members());
        members.removeIf(member -> member.id().equals(device));
        changeMembers(group, members);
    }

    /** Neither a member nor invited any more. */
    void shutOut(String id, String device) {
        store.endInvitation(id, device);
        Group group = store.group(id);
        if (group != null && group.member(device) != null) {
            removeMember(id, device);
        }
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
            refuse(group);
        }
        store.removeGroup(id);
        listener.conversationChanged(id);
    }

    /** Out of {@code group}, or never in it. */
    private void refuse(Group group) {
        if (!group.state().equals(Group.JOINED)) { // a member's keeper announces the group at each return, and hears it then
            store.refuse(group.id(), group.owner());
        }
        tellRefusal(group.owner(), group.id());
    }

    private void tellRefusal(String keeper, String group) {
        post.send(keeper, Protocol.of("group.leave", "id", group));
        post.mark(keeper, group);
    }

    /** {@code device} knows of the refusal: an invitation from now on is a new one. */
    void heard(String device, String group) {
        store.endRefusal(group, device);
    }

    private void invited(String device, JSONObject message) {
        String id = message.optString("id");
        if (store.refused(id, device)) {
            return; // asked before it heard the refusal, which is on its way
        }
        String name = Protocol.cleanName(message.optString("name"));
        name = name.isEmpty() ? "?" : name;
        Group group = store.group(id);
        if (group == null && store.groups().size() < MAX_GROUPS) {
            group = new Group(id, name, device, 0, Group.INVITED, List.of());
        } else if (group != null && group.owner().equals(device) && (group.state().equals(Group.ENDED) || group.state().equals(Group.JOINED))) {
            stopDelivery(device, id); // still joined: removed while this device was away
            group = new Group(id, name, device, 0, Group.INVITED, group.members());
        } else {
            return;
        }
        store.saveGroup(group);
        listener.conversationChanged(id);
    }

    void answerInvitation(String id, boolean accept) {
        Group group = store.group(id);
        if (group == null || !group.state().equals(Group.INVITED)) {
            return;
        }
        if (accept) {
            post.send(group.owner(), Protocol.of("group.join", "id", id));
            store.saveGroup(group.withState(Group.JOINING));
            listener.conversationChanged(id);
        } else {
            refuse(group);
            turnedAway(group);
        }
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
