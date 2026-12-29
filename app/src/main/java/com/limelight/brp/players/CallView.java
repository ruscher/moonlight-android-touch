package com.limelight.brp.players;

import java.util.List;

/** What the window shows of this person's call. {@code members} never includes this person. */
public final class CallView {
    public enum State {IDLE, CALLING, RINGING, ACTIVE}

    /** {@code UNREACHABLE}: failed, and never was connected. */
    public enum LinkState {CONNECTING, CONNECTED, FAILED, UNREACHABLE}

    public record Member(String id, String name, String device, long rank, boolean joined, boolean muted, boolean camera, boolean away, LinkState link) {
    }

    public State state = State.IDLE;
    public String call = "", host = "", group = "", withName = "", withDevice = "";
    public boolean video;
    public List<Member> members = List.of();
    public String presenter = "";
    public boolean muted = true, camera, presenting, watching, reconnecting;
    public List<String> viewers = List.of();
    /** Why the last call ended; "" when nobody has to be told. */
    public String ended = "";

    CallView copy() {
        CallView copy = new CallView();
        copy.state = state;
        copy.call = call;
        copy.host = host;
        copy.group = group;
        copy.withName = withName;
        copy.withDevice = withDevice;
        copy.video = video;
        copy.members = members;
        copy.presenter = presenter;
        copy.muted = muted;
        copy.camera = camera;
        copy.presenting = presenting;
        copy.watching = watching;
        copy.reconnecting = reconnecting;
        copy.viewers = viewers;
        copy.ended = ended;
        return copy;
    }

    public Member member(String id) {
        for (Member member : members) {
            if (member.id.equals(id)) {
                return member;
            }
        }
        return null;
    }

    public int joinedCount() {
        int joined = 1;
        for (Member member : members) {
            joined += member.joined ? 1 : 0;
        }
        return joined;
    }
}
