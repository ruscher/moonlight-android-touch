package com.limelight.brp.players;

import java.util.List;

/** One device of someone this person plays with. {@code person} is the same for the devices that ring together. */
public record Player(String id, String name, String device, String platform, String person, byte[] certificate, List<String> addresses, boolean blocked) {
    /** The id is the digest of the certificate, which as an array would only equal itself. */
    @Override
    public boolean equals(Object other) {
        return other instanceof Player that && id.equals(that.id) && name.equals(that.name) && device.equals(that.device) && platform.equals(that.platform)
                && person.equals(that.person) && addresses.equals(that.addresses) && blocked == that.blocked;
    }

    @Override
    public int hashCode() {
        return id.hashCode();
    }

    Player named(String name, String device, String platform, List<String> addresses) {
        return new Player(id, name, device, platform, person, certificate, addresses, blocked);
    }

    Player blocked(boolean blocked) {
        return new Player(id, name, device, platform, person, certificate, addresses, blocked);
    }

    Player ofPerson(String person) {
        return new Player(id, name, device, platform, person, certificate, addresses, blocked);
    }
}
