package com.limelight.brp.players;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** A group of players, kept by the device that made it ({@code owner}). */
public record Group(String id, String name, String owner, long rev, String state, List<Member> members) {
    /** "invited" asks the person; "joining" waits for the owner; "ended" stays readable. */
    public static final String INVITED = "invited", JOINING = "joining", JOINED = "joined", ENDED = "ended";

    public record Member(String id, String name, String device) {
        static Member of(JSONObject member) {
            String name = Protocol.cleanName(member.optString("name"));
            return new Member(member.optString("id"), name.isEmpty() ? "?" : name, Protocol.cleanName(member.optString("device")));
        }

        JSONObject json() {
            JSONObject json = new JSONObject();
            Protocol.put(json, "id", id);
            Protocol.put(json, "name", name);
            Protocol.put(json, "device", device);
            return json;
        }
    }

    Group withState(String state) {
        return new Group(id, name, owner, rev, state, members);
    }

    Group withMembers(List<Member> members) {
        return new Group(id, name, owner, rev + 1, state, members);
    }

    public Member member(String device) {
        for (Member member : members) {
            if (member.id.equals(device)) {
                return member;
            }
        }
        return null;
    }

    JSONArray membersJson() {
        JSONArray array = new JSONArray();
        for (Member member : members) {
            array.put(member.json());
        }
        return array;
    }

    static List<Member> members(JSONArray array) {
        List<Member> members = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            members.add(Member.of(array.optJSONObject(i)));
        }
        return members;
    }
}
