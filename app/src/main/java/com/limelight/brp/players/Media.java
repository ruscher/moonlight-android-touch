package com.limelight.brp.players;

import org.json.JSONObject;

import java.util.Set;

/** The sound and pictures of the call, as {@link CallClient} drives them. */
interface Media {
    void begin();

    void end();

    void addPeer(String peer, boolean offer, long gen);

    void removePeer(String peer);

    void signal(String peer, String kind, long gen, JSONObject body);

    void setMicrophone(boolean on);

    void setCamera(boolean on);

    /** Who receives this device's screen now. */
    void setViewers(Set<String> viewers);

    void stopScreen();
}
