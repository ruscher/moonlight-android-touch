package com.limelight.brp.players;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The calls this device hosts: who rings, who is in, and who may see whom.
 *
 * A call is hosted by one device: the caller's, or for a group the device that keeps
 * the group. Only the host changes the member list; everyone, the hosting person
 * included, takes part through a {@link CallClient}. Sound and pictures never pass
 * through here: the host only hands on the WebRTC descriptions between members, over
 * connections that are already authenticated.
 */
final class CallHost {
    static final int RING_SECONDS = 45;
    static final int AWAY_SECONDS = 30;

    interface Post {
        boolean send(String device, JSONObject message);
    }

    /** Someone to call, on one device; the devices of one person ring together. */
    record Callee(String id, String name, String device, long rank, String person) {
    }

    private static final class Member {
        final Callee who;
        boolean joined, muted = true, camera, away;
        Schedule.Timer timer;

        Member(Callee who) {
            this.who = who;
        }

        void stopTimer() {
            if (timer != null) {
                timer.cancel();
                timer = null;
            }
        }

        JSONObject json() {
            JSONObject json = person();
            Protocol.put(json, "rank", who.rank);
            Protocol.put(json, "joined", joined);
            Protocol.put(json, "muted", muted);
            Protocol.put(json, "camera", camera);
            Protocol.put(json, "away", away);
            return json;
        }

        JSONObject person() {
            return new Group.Member(who.id, who.name, who.device).json();
        }
    }

    private static final class Hosted {
        final String id, group, starter;
        final boolean video;
        final Map<String, Member> members = new LinkedHashMap<>();
        long rev;
        String presenter = "";
        boolean talked;
        String lastRefusal = "unreachable";

        Hosted(String id, String group, String starter, boolean video) {
            this.id = id;
            this.group = group;
            this.starter = starter;
            this.video = video;
        }

        List<Member> joined() {
            List<Member> joined = new ArrayList<>();
            for (Member member : members.values()) {
                if (member.joined) {
                    joined.add(member);
                }
            }
            return joined;
        }

        /** The other devices of this person that still ring. */
        List<Member> ringingWith(Member one) {
            List<Member> same = new ArrayList<>();
            for (Member member : members.values()) {
                if (member != one && !member.joined && member.who.person.equals(one.who.person)) {
                    same.add(member);
                }
            }
            return same;
        }
    }

    private final Post post;
    private final Schedule schedule;
    private final Map<String, Hosted> calls = new HashMap<>();

    CallHost(Post post, Schedule schedule) {
        this.post = post;
        this.schedule = schedule;
    }

    void start(String call, Callee starter, List<Callee> callees, String group, boolean video) {
        if (calls.containsKey(call)) {
            return;
        }
        Hosted hosted = new Hosted(call, group, starter.id, video);
        calls.put(call, hosted);
        Member first = new Member(starter);
        first.joined = true;
        hosted.members.put(starter.id, first);
        for (Callee callee : callees) {
            ring(hosted, callee);
        }
        settle(hosted);
    }

    /** Invites one more person into a call that is going on. */
    boolean add(String call, Callee callee) {
        Hosted hosted = calls.get(call);
        if (hosted == null || hosted.members.containsKey(callee.id) || hosted.members.size() >= Protocol.MAX_MEMBERS) {
            return false;
        }
        boolean rang = ring(hosted, callee);
        settle(hosted);
        return rang;
    }

    /**
     * Lets {@code callee} in at its own wish. It takes part in no call now: a place it still has is from before
     * it was lost. A call that nobody else had joined ends here, for a new one.
     */
    boolean enter(String call, Callee callee) {
        Hosted hosted = calls.get(call);
        if (hosted != null && hosted.members.containsKey(callee.id)) {
            remove(hosted, hosted.members.get(callee.id), "", false);
            if (hosted.joined().isEmpty()) {
                end(hosted, "ended");
            }
        }
        return add(call, callee);
    }

    boolean hosts(String call) {
        return calls.containsKey(call);
    }

    /** The call going on in {@code group}, or "". */
    String groupCall(String group) {
        for (Hosted hosted : calls.values()) {
            if (!group.isEmpty() && hosted.group.equals(group)) {
                return hosted.id;
            }
        }
        return "";
    }

    private boolean ring(Hosted hosted, Callee callee) {
        Member starter = hosted.members.get(hosted.starter);
        if (starter == null) {
            starter = hosted.members.values().iterator().next();
        }
        JSONObject ring = Protocol.of("call.ring", "call", hosted.id, "from", starter.person(), "video", hosted.video, "secs", RING_SECONDS);
        if (!hosted.group.isEmpty()) {
            Protocol.put(ring, "group", hosted.group);
        }
        if (hosted.members.containsKey(callee.id) || !post.send(callee.id, ring)) {
            return false;
        }
        Member member = new Member(callee);
        member.timer = schedule.later(RING_SECONDS, () -> refused(hosted, member, "missed", false));
        hosted.members.put(callee.id, member);
        return true;
    }

    void said(String device, JSONObject message) {
        Hosted hosted = calls.get(message.optString("call"));
        Member member = hosted != null ? hosted.members.get(device) : null;
        String kind = message.optString("t");
        if (member == null) {
            if (kind.equals("call.accept") || kind.equals("call.rejoin")) {
                post.send(device, Protocol.of("call.end", "call", message.optString("call"), "reason", "unknown"));
            }
            return;
        }
        switch (kind) {
            case "call.accept" -> accept(hosted, member);
            case "call.decline" -> refused(hosted, member, "declined", true);
            case "call.busy" -> refused(hosted, member, "busy", false);
            default -> {
                if (member.joined) {
                    fromJoined(hosted, member, kind, message);
                }
            }
        }
    }

    private void fromJoined(Hosted hosted, Member member, String kind, JSONObject message) {
        switch (kind) {
            case "call.leave" -> remove(hosted, member, "", true);
            case "call.rejoin" -> {
                member.away = false;
                member.stopTimer();
                settle(hosted);
            }
            case "call.self" -> {
                member.muted = message.optBoolean("muted");
                member.camera = message.optBoolean("camera");
                settle(hosted);
            }
            case "call.stage" -> stage(hosted, member, message.optBoolean("on"));
            case "call.signal" -> {
                Member other = hosted.members.get(message.optString("peer"));
                if (other != null && other.joined && other != member) {
                    post.send(other.who.id, Protocol.of("call.signal", "call", hosted.id, "peer", member.who.id, "kind", message.optString("kind"),
                            "gen", message.optLong("gen"), "body", message.optJSONObject("body")));
                }
            }
            default -> {
            }
        }
    }

    private void accept(Hosted hosted, Member member) {
        if (member.joined) {
            return;
        }
        if (hosted.joined().size() >= Protocol.MAX_IN_CALL) {
            remove(hosted, member, "full", true);
            return;
        }
        member.stopTimer();
        member.joined = true;
        hosted.talked = true;
        for (Member other : hosted.ringingWith(member)) {
            remove(hosted, other, "elsewhere", false);
        }
        settle(hosted);
    }

    private void refused(Hosted hosted, Member member, String reason, boolean person) {
        if (member.joined || hosted.members.get(member.who.id) != member) {
            return;
        }
        hosted.lastRefusal = reason;
        if (person) {
            for (Member other : hosted.ringingWith(member)) {
                remove(hosted, other, "elsewhere", false);
            }
        }
        remove(hosted, member, reason.equals("missed") ? "missed" : "", true);
    }

    private void stage(Hosted hosted, Member member, boolean on) {
        String id = member.who.id;
        if (on) {
            hosted.presenter = id; // whoever showed a screen before stops on seeing the roster
        } else if (hosted.presenter.equals(id)) {
            hosted.presenter = "";
        }
        settle(hosted);
    }

    /** The hosting person puts {@code device} out of the call. */
    void remove(String call, String device) {
        Hosted hosted = calls.get(call);
        if (hosted != null && hosted.members.containsKey(device)) {
            remove(hosted, hosted.members.get(device), "removed", true);
        }
    }

    private void remove(Hosted hosted, Member member, String reason, boolean settle) {
        member.stopTimer();
        hosted.members.remove(member.who.id);
        if (hosted.presenter.equals(member.who.id)) {
            hosted.presenter = "";
        }
        if (!reason.isEmpty()) {
            post.send(member.who.id, Protocol.of("call.end", "call", hosted.id, "reason", reason));
        }
        if (settle) {
            settle(hosted);
        }
    }

    void offline(String device) {
        for (Hosted hosted : new ArrayList<>(calls.values())) {
            Member member = hosted.members.get(device);
            if (member == null) {
                continue;
            }
            if (!member.joined) {
                refused(hosted, member, "unreachable", false);
            } else if (!member.away) {
                member.away = true;
                member.timer = schedule.later(AWAY_SECONDS, () -> remove(hosted, member, "", true));
                settle(hosted);
            }
        }
    }

    /** No longer trusted: out of every call at once. */
    void forget(String device) {
        for (String call : new ArrayList<>(calls.keySet())) {
            remove(call, device);
        }
    }

    /** Ends the call when nobody is left to talk to, else tells everyone how it stands. */
    private void settle(Hosted hosted) {
        List<Member> joined = hosted.joined();
        boolean ringing = joined.size() < hosted.members.size();
        if (joined.isEmpty() || joined.size() == 1 && !ringing) {
            end(hosted, hosted.talked ? "ended" : hosted.lastRefusal);
            return;
        }
        hosted.rev++;
        for (Member member : joined) {
            JSONArray members = new JSONArray();
            for (Member each : hosted.members.values()) {
                members.put(each.json());
            }
            JSONObject roster = Protocol.of("call.roster", "call", hosted.id, "rev", hosted.rev, "members", members);
            if (!hosted.presenter.isEmpty()) {
                Protocol.put(roster, "presenter", hosted.presenter);
            }
            post.send(member.who.id, roster);
        }
    }

    private void end(Hosted hosted, String reason) {
        calls.remove(hosted.id);
        for (Member member : hosted.members.values()) {
            member.stopTimer();
            post.send(member.who.id, Protocol.of("call.end", "call", hosted.id, "reason", member.joined ? reason : "cancelled"));
        }
    }

    /** Ends {@code call} for everyone. */
    void end(String call) {
        Hosted hosted = calls.get(call);
        if (hosted != null) {
            end(hosted, "ended");
        }
    }

    void stop() {
        for (String call : new ArrayList<>(calls.keySet())) {
            end(call);
        }
    }
}
