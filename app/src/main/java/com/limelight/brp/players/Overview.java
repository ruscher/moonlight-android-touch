package com.limelight.brp.players;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Everything the list of players and conversations shows. */
public record Overview(State state, String myId, int port, List<PlayerView> players, List<Group> groups,
                       Map<String, ChatMessage> last, Map<String, Integer> unread, Set<String> quiet) {
    /** UNREADABLE: the conversations could not be opened now. DAMAGED: they never will. */
    public enum State {OFF, STARTING, ON, FAILED, UNREADABLE, DAMAGED}

    /** {@code problem} is why it is offline: "no-route", "refused", "removed", "version" or "". */
    public record PlayerView(Player player, boolean online, String problem, Set<String> abilities) {
        public boolean canTalk() {
            return online && abilities.contains("voice");
        }
    }

    static Overview empty(State state) {
        return new Overview(state, "", 0, List.of(), List.of(), Map.of(), Map.of(), Set.of());
    }

    public PlayerView player(String device) {
        for (PlayerView view : players) {
            if (view.player.id().equals(device)) {
                return view;
            }
        }
        return null;
    }

    public Group group(String id) {
        for (Group group : groups) {
            if (group.id().equals(id)) {
                return group;
            }
        }
        return null;
    }

    public String nameOf(String conversation) {
        PlayerView view = player(conversation);
        Group group = group(conversation);
        return view != null ? view.player.name() : group != null ? group.name() : "";
    }

    /** Whether someone else uses this name too, so that the device has to be told as well. */
    public boolean sameName(Player player) {
        for (PlayerView view : players) {
            if (!view.player.id().equals(player.id()) && view.player.name().equalsIgnoreCase(player.name())) {
                return true;
            }
        }
        return false;
    }

    /** What arrived and was not read, except in the conversations that are quiet. */
    public int unreadCount() {
        int count = 0;
        for (Map.Entry<String, Integer> each : unread.entrySet()) {
            count += quiet.contains(each.getKey()) ? 0 : each.getValue();
        }
        return count;
    }
}
