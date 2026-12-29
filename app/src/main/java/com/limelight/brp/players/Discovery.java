package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

import com.limelight.LimeLog;

import java.util.ArrayDeque;

/**
 * Finds known players again when their address changed, over mDNS.
 *
 * Only a name made from the device id is announced, never the person's. What is found
 * is no proof of anything: it only says where to try the authenticated connection.
 */
@TargetApi(26)
final class Discovery {
    static final int NAME_LENGTH = 16; // hexadecimal digits of the device id
    private static final String SERVICE = "_brp-players._tcp";

    interface Found {
        void at(String start, String address);
    }

    private final NsdManager manager;
    private final Loop loop;
    private final String name;
    private final int port;
    private final Found found;
    /** Android answers one question at a time. */
    private final ArrayDeque<NsdServiceInfo> asking = new ArrayDeque<>();
    private boolean stopped;

    private final NsdManager.RegistrationListener announced = new NsdManager.RegistrationListener() {
        @Override
        public void onServiceRegistered(NsdServiceInfo info) {
        }

        @Override
        public void onRegistrationFailed(NsdServiceInfo info, int error) {
            LimeLog.warning("Players: this device could not be announced: " + error);
        }

        @Override
        public void onServiceUnregistered(NsdServiceInfo info) {
        }

        @Override
        public void onUnregistrationFailed(NsdServiceInfo info, int error) {
        }
    };

    private final NsdManager.DiscoveryListener browsing = new NsdManager.DiscoveryListener() {
        @Override
        public void onServiceFound(NsdServiceInfo info) {
            loop.post(() -> {
                String seen = info.getServiceName();
                if (!stopped && seen.length() == NAME_LENGTH && !seen.equals(name)) {
                    asking.add(info);
                    if (asking.size() == 1) {
                        ask();
                    }
                }
            });
        }

        @Override
        public void onStartDiscoveryFailed(String type, int error) {
            LimeLog.warning("Players: nobody can be looked for: " + error);
        }

        @Override
        public void onStopDiscoveryFailed(String type, int error) {
        }

        @Override
        public void onDiscoveryStarted(String type) {
        }

        @Override
        public void onDiscoveryStopped(String type) {
        }

        @Override
        public void onServiceLost(NsdServiceInfo info) {
        }
    };

    Discovery(Context context, Loop loop, String device, int port, Found found) {
        this.manager = context.getSystemService(NsdManager.class);
        this.loop = loop;
        this.name = device.substring(0, NAME_LENGTH);
        this.port = port;
        this.found = found;
    }

    void start() {
        if (manager == null) {
            return;
        }
        NsdServiceInfo mine = new NsdServiceInfo();
        mine.setServiceName(name);
        mine.setServiceType(SERVICE);
        mine.setPort(port);
        manager.registerService(mine, NsdManager.PROTOCOL_DNS_SD, announced);
        manager.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, browsing);
    }

    @SuppressWarnings("deprecation") // the replacement needs API 34
    private void ask() {
        NsdServiceInfo next = asking.peek();
        if (next == null || stopped) {
            return;
        }
        manager.resolveService(next, new NsdManager.ResolveListener() {
            @Override
            public void onServiceResolved(NsdServiceInfo info) {
                loop.post(() -> answered(info));
            }

            @Override
            public void onResolveFailed(NsdServiceInfo info, int error) {
                loop.post(() -> answered(null));
            }
        });
    }

    @SuppressWarnings("deprecation")
    private void answered(NsdServiceInfo info) {
        NsdServiceInfo asked = asking.poll();
        if (stopped || asked == null) {
            return;
        }
        if (info != null && info.getHost() != null && !info.getHost().isLinkLocalAddress()) {
            String address = Protocol.joinAddress(info.getHost().getHostAddress(), info.getPort());
            if (Protocol.Address.of(address) != null) {
                found.at(asked.getServiceName(), address);
            }
        }
        ask();
    }

    void stop() {
        if (manager == null || stopped) {
            return;
        }
        stopped = true;
        end(() -> manager.unregisterService(announced));
        end(() -> manager.stopServiceDiscovery(browsing));
    }

    /** Android refuses to end what it could not begin, and may not have told that yet. */
    private static void end(Runnable work) {
        try {
            work.run();
        } catch (IllegalArgumentException e) {
            LimeLog.info("Players: the search had not begun: " + e.getMessage());
        }
    }
}
