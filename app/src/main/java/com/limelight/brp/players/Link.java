package com.limelight.brp.players;

import android.annotation.TargetApi;

import com.limelight.LimeLog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;

/**
 * The authenticated connections between this device and its players.
 *
 * A connection is trusted because the certificate it presented is one the person
 * accepted before; an address or a network never is. Two devices keep a single
 * connection: when both dial at once, the one dialed by the lower device id stays.
 *
 * What is kept here belongs to the {@link Loop}; each connection has one thread that
 * waits for its messages and one that writes them.
 */
@TargetApi(26)
final class Link {
    private static final int PORTS_TRIED = 10;
    private static final int CONNECT_TIMEOUT_MS = 6000;
    /** The lower device id dials first, so that two devices rarely meet halfway. */
    static final double SECOND_DIALER_WAITS = 1.5;
    private static final int HELLO_TIMEOUT_MS = 10_000;
    private static final double PING_EVERY = 20;
    private static final long SILENT_AFTER_MS = 50_000;
    private static final double DUPLICATE_PROBE = 4;
    private static final int APPROVAL_TIMEOUT_MS = 120_000;
    private static final double[] DIAL_DELAYS = {2, 5, 15, 45, 120};
    private static final int GOODBYE_MS = 3000;
    private static final int MAX_PENDING_WRITE = 1024 * 1024;
    private static final int MAX_STRANGERS = 16;
    /** A burst of WebRTC candidates or late messages is ordinary; a steady flood is read no faster than this. */
    private static final int RATE_PER_SECOND = 40;
    private static final int RATE_BURST = 400;

    /** Someone's device, as the person accepted it. */
    record Contact(String id, byte[] certificate, List<String> addresses) {
    }

    /** A device that redeems an invitation, or whose invitation was redeemed. */
    public record PairRequest(String id, byte[] certificate, String name, String device, String platform, List<String> addresses) {
    }

    /** Who the connections report to, always on the loop. */
    interface Listener {
        JSONObject myHello();

        void online(String device, JSONObject hello, String address);

        void offline(String device, String reason);

        /** Why {@code device} is not connected changed ({@link #problem}). */
        void unreachable(String device);

        void said(String device, JSONObject message);

        /** {@code device} handled everything sent to it before {@link #mark}. */
        void reached(String device, String mark);

        /** "" when the invitation is good, else the reason to refuse it. */
        String redeem(String invite, String secret, PairRequest request);

        /** Asks the person; completed from the loop. */
        CompletableFuture<Boolean> approve(PairRequest request);

        /** The other side left, or waited too long: the question is over. */
        void approvalOver(String device);
    }

    /** Why an invitation did not work: a word of the protocol, or "unreachable" and others of this program. */
    static final class PairFailed extends Exception {
        final String reason;

        PairFailed(String reason) {
            super(reason);
            this.reason = reason;
        }
    }

    interface Waiting {
        void answered(JSONObject who);
    }

    final Identity identity;
    private final Loop loop;
    private final Listener listener;
    private final ThreadPoolExecutor workers;
    private final Map<String, Contact> contacts = new ConcurrentHashMap<>();
    private final Map<String, Connection> connections = new HashMap<>();
    private final Map<String, Dialer> dialers = new HashMap<>();
    private final Map<String, String> problems = new HashMap<>();
    private final AtomicInteger strangers = new AtomicInteger();
    private ServerSocket server;
    private volatile boolean stopped;
    int port;

    Link(Identity identity, Loop loop, Listener listener) {
        this.identity = identity;
        this.loop = loop;
        this.listener = listener;
        this.workers = new ThreadPoolExecutor(0, Integer.MAX_VALUE, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), work -> {
            Thread thread = new Thread(work, "Players connection");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.DiscardPolicy());
    }

    /** Listens, on another free port when {@code wanted} is taken. */
    void start(int wanted) throws IOException {
        server = listenNear(wanted);
        port = server.getLocalPort();
        ServerSocket listening = server;
        workers.execute(() -> acceptAll(listening));
        for (String device : contacts.keySet()) {
            dial(device, null);
        }
    }

    private static ServerSocket listenNear(int wanted) throws IOException {
        for (int each = wanted; wanted != 0 && each < wanted + PORTS_TRIED; each++) {
            try {
                return listen(each);
            } catch (java.net.BindException taken) {
                // Friends remember the port, so the next one is tried before a random one.
            }
        }
        return listen(0);
    }

    private static ServerSocket listen(int port) throws IOException {
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        try {
            socket.bind(new InetSocketAddress(port));
        } catch (IOException e) {
            socket.close();
            throw e;
        }
        return socket;
    }

    void stop() {
        stopped = true;
        closeQuietly(server);
        for (Dialer dialer : dialers.values()) {
            dialer.cancel();
        }
        dialers.clear();
        List<Connection> open = new ArrayList<>(connections.values());
        for (Connection connection : open) {
            connection.send(Protocol.of("bye", "reason", "going"));
            drop(connection, "going");
        }
        workers.execute(() -> {
            // Whoever does not take the goodbye in time is left without it.
            try {
                Thread.sleep(GOODBYE_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            for (Connection connection : open) {
                connection.wire.abort();
            }
        });
        workers.shutdown();
    }

    // Contacts

    /** Accepts {@code contact} and looks for it, after {@code wait} seconds when the caller knows who dials first. */
    void trust(Contact contact, Double wait) {
        contacts.put(contact.id, contact);
        if (server != null) {
            dial(contact.id, wait);
        }
    }

    void distrust(String device) {
        contacts.remove(device);
        problems.remove(device);
        Dialer dialer = dialers.remove(device);
        if (dialer != null) {
            dialer.cancel();
        }
        Connection connection = connections.get(device);
        if (connection != null) {
            connection.send(Protocol.of("bye", "reason", "removed"));
            drop(connection, "removed");
        }
    }

    boolean online(String device) {
        return connections.containsKey(device);
    }

    String problem(String device) {
        String problem = problems.get(device);
        return problem != null ? problem : "";
    }

    boolean send(String device, JSONObject message) {
        Connection connection = connections.get(device);
        return connection != null && connection.send(message);
    }

    /** Reports {@code mark} once {@code device} handled what was sent until now; never, when the connection ends first. */
    void mark(String device, String mark) {
        Connection connection = connections.get(device);
        if (connection != null) {
            connection.ping(mark);
        }
    }

    /** The network changed: try now instead of later. */
    void lookAgain() {
        for (Dialer dialer : new ArrayList<>(dialers.values())) {
            dialer.wake();
        }
    }

    /** {@code device} was seen at {@code address}. */
    void lookAt(String device, String address) {
        Contact known = contacts.get(device);
        if (known == null) {
            return;
        }
        LinkedHashSet<String> addresses = new LinkedHashSet<>();
        addresses.add(address);
        addresses.addAll(known.addresses);
        contacts.put(device, new Contact(device, known.certificate, new ArrayList<>(addresses).subList(0, Math.min(8, addresses.size()))));
        Dialer dialer = dialers.get(device);
        if (dialer != null) {
            dialer.wake();
        }
    }

    // Dialing

    private void dial(String device, Double wait) {
        if (stopped || server == null || connections.containsKey(device) || dialers.containsKey(device)) {
            return;
        }
        Dialer dialer = new Dialer(device);
        dialers.put(device, dialer);
        dialer.pause(wait != null ? wait : identity.id.compareTo(device) > 0 ? SECOND_DIALER_WAITS : 0);
    }

    /** Looks for one device until it is connected or no longer a contact. */
    private final class Dialer {
        private final String device;
        private Schedule.Timer timer;
        private int attempt;
        private boolean dialing;

        Dialer(String device) {
            this.device = device;
        }

        void pause(double seconds) {
            timer = loop.later(seconds, this::tryAll);
        }

        void wake() {
            attempt = 0;
            if (!dialing && timer != null) {
                timer.cancel();
                pause(0);
            }
        }

        void cancel() {
            if (timer != null) {
                timer.cancel();
            }
            timer = null;
            dialing = false;
        }

        private boolean over() {
            return dialers.get(device) != this;
        }

        private void tryAll() {
            Contact contact = contacts.get(device);
            if (over() || contact == null || connections.containsKey(device)) {
                dialers.remove(device, this);
                return;
            }
            dialing = true;
            JSONObject hello = listener.myHello();
            workers.execute(() -> {
                Dialed result = new Dialed("no-route", null, null);
                for (String address : contact.addresses) {
                    result = dialOnce(contact, address, hello);
                    if (result.reason.isEmpty() || result.reason.equals("version") || result.reason.equals("removed")) {
                        break;
                    }
                }
                Dialed last = result;
                loop.post(() -> tried(last));
            });
        }

        private void tried(Dialed result) {
            dialing = false;
            String reason = result.reason;
            boolean over = over();
            if (stopped || !contacts.containsKey(device) || over && !reason.isEmpty()) {
                closeQuietly(result.socket);
                return;
            }
            if (reason.isEmpty()) {
                // The other device may have come in meanwhile: both sides keep the same one of the two.
                dialers.remove(device, this);
                reason = adopt(device, result.socket, result.hello, identity.id);
                if (over) {
                    return;
                }
                if (reason.isEmpty()) {
                    problems.remove(device);
                    return;
                }
                dialers.put(device, this);
            }
            // What the other side said stands until it says something else.
            String before = problems.get(device);
            boolean said = ("version".equals(before) || "removed".equals(before)) && (reason.equals("no-route") || reason.equals("refused"));
            if (!said && !connections.containsKey(device) && !reason.equals(problems.put(device, reason))) {
                listener.unreachable(device);
            }
            double seconds = DIAL_DELAYS[Math.min(attempt, DIAL_DELAYS.length - 1)];
            attempt++;
            pause(seconds * (0.8 + Math.random() * 0.4));
        }
    }

    private record Dialed(String reason, Wire socket, JSONObject hello) {
    }

    private Dialed dialOnce(Contact contact, String address, JSONObject myHello) {
        Protocol.Address target = Protocol.Address.of(address);
        if (target == null) {
            return new Dialed("no-route", null, null);
        }
        Wire wire = null;
        try {
            wire = Wire.dial(target, identity.dialing(contact.certificate));
        } catch (SSLHandshakeException e) {
            // Another device has this address now, or it refused the handshake.
            return new Dialed(causedBy(e, CertificateException.class) ? "no-route" : "refused", null, null);
        } catch (IOException | GeneralSecurityException e) {
            return new Dialed("no-route", null, null);
        }
        try {
            wire.write(myHello);
            JSONObject hello = wire.readKnown(HELLO_TIMEOUT_MS);
            String type = hello.optString("t");
            if (type.equals("hello")) {
                return new Dialed("", wire, hello);
            }
            wire.abort();
            return new Dialed(type.equals("bye") ? hello.optString("reason") : "no-route", null, null);
        } catch (SSLException e) {
            wire.abort();
            return new Dialed("removed", null, null); // it no longer knows this device's certificate
        } catch (IOException | Protocol.Refused e) {
            wire.abort();
            return new Dialed("no-route", null, null);
        }
    }

    private static boolean causedBy(Throwable error, Class<? extends Throwable> kind) {
        for (Throwable each = error; each != null; each = each.getCause()) {
            if (kind.isInstance(each)) {
                return true;
            }
        }
        return false;
    }

    // Answering

    private void acceptAll(ServerSocket listening) {
        while (!stopped) {
            Socket socket;
            try {
                socket = listening.accept();
            } catch (IOException e) {
                if (!stopped) {
                    LimeLog.warning("Players: no longer listening: " + e.getClass().getSimpleName());
                }
                return;
            }
            InetAddress from = socket.getInetAddress();
            if (!Protocol.isPrivate(from.getAddress()) || strangers.get() >= MAX_STRANGERS) {
                closeQuietly(socket);
                continue;
            }
            strangers.incrementAndGet();
            workers.execute(() -> {
                try {
                    answer(socket);
                } finally {
                    strangers.decrementAndGet();
                }
            });
        }
    }

    private void answer(Socket socket) {
        Wire wire = null;
        // The timeout of a read starts again with every byte, and a stranger could send them one by one.
        Schedule.Timer late = loop.later(HELLO_TIMEOUT_MS / 1000.0, () -> closeQuietly(socket));
        try {
            List<byte[]> known = new ArrayList<>();
            for (Contact contact : contacts.values()) {
                known.add(contact.certificate);
            }
            wire = Wire.answer(socket, identity.answering(known));
            JSONObject first = wire.readKnown(HELLO_TIMEOUT_MS);
            late.cancel();
            String device = wire.device();
            String type = first.optString("t");
            if (!device.isEmpty() && type.equals("hello")) {
                Wire accepted = wire;
                loop.post(() -> welcome(device, accepted, first));
            } else if (device.isEmpty() && type.equals("pair")) {
                answerPair(wire, first);
            } else {
                wire.abort();
            }
        } catch (IOException | GeneralSecurityException | Protocol.Refused e) {
            late.cancel();
            LimeLog.info("Players: a connection ended before it was accepted: " + e.getClass().getSimpleName());
            if (wire != null) {
                wire.abort();
            } else {
                closeQuietly(socket);
            }
        }
    }

    private void welcome(String device, Wire wire, JSONObject hello) {
        if (stopped) {
            wire.abort();
        } else if (!contacts.containsKey(device)) {
            refuse(wire, Protocol.of("bye", "reason", "removed")); // forgotten between the handshake and now
        } else if (Protocol.commonVersion(hello.optLong("v"), hello.optLong("min")) == 0) {
            problems.put(device, "version");
            refuse(wire, Protocol.of("bye", "reason", "version"));
        } else {
            JSONObject mine = listener.myHello();
            Connection connection = new Connection(device, wire, device);
            connection.send(mine);
            adopt(connection, hello);
        }
    }

    private void refuse(Wire wire, JSONObject last) {
        workers.execute(() -> {
            try {
                wire.write(last);
            } catch (IOException e) {
                LimeLog.info("Players: the other side left first");
            }
            wire.close();
        });
    }

    private String adopt(String device, Wire wire, JSONObject hello, String dialedBy) {
        return adopt(new Connection(device, wire, dialedBy), hello);
    }

    /** Makes this the connection to its device; "" or the reason it was not kept. */
    private String adopt(Connection connection, JSONObject hello) {
        String device = connection.device;
        if (Protocol.commonVersion(hello.optLong("v"), hello.optLong("min")) == 0) {
            connection.refuse("version");
            return "version";
        }
        Connection old = connections.get(device);
        if (old != null) {
            String lower = identity.id.compareTo(device) < 0 ? identity.id : device;
            if (!old.dialedBy.equals(connection.dialedBy) && old.dialedBy.equals(lower)) {
                connection.refuse("duplicate");
                // The other side dials only when it lost its end, or at the same moment as this one.
                long asked = now();
                old.ping("");
                loop.later(DUPLICATE_PROBE, () -> {
                    if (old.heard < asked) {
                        drop(old, "lost");
                    }
                });
                return "";
            }
            drop(old, "replaced");
        }
        connections.put(device, connection);
        problems.remove(device);
        Dialer dialer = dialers.remove(device);
        if (dialer != null) {
            dialer.cancel();
        }
        connection.start();
        listener.online(device, hello, connection.wire.host());
        return "";
    }

    private void drop(Connection connection, String reason) {
        if (connection.closing) {
            return;
        }
        connection.close();
        if (connections.get(connection.device) != connection) {
            return;
        }
        connections.remove(connection.device);
        if (reason.equals("version") || reason.equals("removed")) {
            problems.put(connection.device, reason);
        }
        if (!reason.equals("replaced")) {
            listener.offline(connection.device, reason);
            if (contacts.containsKey(connection.device)) {
                dial(connection.device, null);
            }
        }
    }

    private static long now() {
        return System.nanoTime() / 1_000_000;
    }

    private final class Connection {
        private static final byte[] LAST = new byte[0];

        final String device;
        final Wire wire;
        final String dialedBy;
        private final LinkedBlockingQueue<byte[]> outgoing = new LinkedBlockingQueue<>();
        private final AtomicInteger pending = new AtomicInteger();
        private Schedule.Timer ping;
        /** Of the pings without an answer; "" for a mere sign of life. */
        private final ArrayDeque<String> marks = new ArrayDeque<>();
        long heard = now();
        boolean closing;
        private boolean writing;

        Connection(String device, Wire wire, String dialedBy) {
            this.device = device;
            this.wire = wire;
            this.dialedBy = dialedBy;
        }

        void start() {
            startWriting();
            workers.execute(this::readAll);
            ping = loop.later(PING_EVERY, this::keepAlive);
        }

        private void startWriting() {
            if (!writing) {
                writing = true;
                workers.execute(this::writeAll);
            }
        }

        boolean send(JSONObject message) {
            if (closing) {
                return false;
            }
            if (pending.get() > MAX_PENDING_WRITE) {
                wire.abort(); // the other side stopped reading
                return false;
            }
            byte[] frame = Protocol.encode(message);
            pending.addAndGet(frame.length);
            outgoing.add(frame);
            return true;
        }

        void ping(String mark) {
            if (send(Protocol.of("ping"))) {
                marks.add(mark);
            }
        }

        void refuse(String reason) {
            send(Protocol.of("bye", "reason", reason));
            close();
        }

        /** What was sent before still leaves, unless the other side does not take it in time. */
        void close() {
            closing = true;
            if (ping != null) {
                ping.cancel();
            }
            outgoing.add(LAST);
            startWriting();
            if (!stopped) {
                loop.later(GOODBYE_MS / 1000.0, wire::abort);
            }
        }

        private void writeAll() {
            try {
                for (byte[] frame = outgoing.take(); frame != LAST; frame = outgoing.take()) {
                    wire.write(frame);
                    pending.addAndGet(-frame.length);
                }
                wire.close();
            } catch (IOException | InterruptedException e) {
                wire.abort(); // the reading side notices and tells
            }
        }

        private void readAll() {
            String reason = "lost";
            double allowance = RATE_BURST;
            long last = now();
            try {
                wire.waitForever();
                while (true) {
                    JSONObject message = wire.read();
                    long at = now();
                    allowance = Math.min(RATE_BURST, allowance + (at - last) * RATE_PER_SECOND / 1000.0) - 1;
                    last = at;
                    if (allowance < 0) {
                        Thread.sleep((long) (-allowance * 1000 / RATE_PER_SECOND));
                    }
                    String type = message == null ? "" : message.optString("t");
                    if (type.equals("bye")) {
                        reason = message.optString("reason");
                        break;
                    }
                    loop.post(() -> {
                        heard = at;
                        if (closing || type.isEmpty()) {
                            return;
                        }
                        if (type.equals("pong")) {
                            String mark = marks.poll();
                            if (mark != null && !mark.isEmpty()) {
                                listener.reached(device, mark);
                            }
                        } else if (type.equals("ping")) {
                            send(Protocol.of("pong"));
                        } else {
                            listener.said(device, message);
                        }
                    });
                }
            } catch (IOException | InterruptedException e) {
                reason = "lost";
            } catch (Protocol.Refused e) {
                LimeLog.warning("Players: connection closed: " + e.getMessage());
                reason = "protocol";
            }
            String why = reason;
            loop.post(() -> drop(this, why));
        }

        private void keepAlive() {
            if (now() - heard > SILENT_AFTER_MS) {
                drop(this, "lost");
                return;
            }
            ping("");
            ping = loop.later(PING_EVERY, this::keepAlive);
        }
    }

    // Invitations

    private void answerPair(Wire wire, JSONObject first) throws IOException {
        if (Protocol.commonVersion(first.optLong("v"), first.optLong("min")) == 0) {
            wire.finish(Protocol.of("pair.no", "reason", "version"));
            return;
        }
        PairRequest request;
        try {
            byte[] certificate = Identity.certificate(Base64.getDecoder().decode(first.optString("cert"))).getEncoded();
            JSONArray addresses = new JSONArray();
            if (first.optInt("port") > 0) {
                addresses.put(Protocol.joinAddress(wire.host(), first.optInt("port")));
            }
            JSONArray more = first.optJSONArray("addrs");
            for (int i = 0; more != null && i < more.length(); i++) {
                addresses.put(more.opt(i));
            }
            request = new PairRequest(Protocol.deviceId(certificate), certificate, nameOr(first.optString("name"), "?"),
                    Protocol.cleanName(first.optString("device")), first.optString("platform"), Protocol.reachable(addresses));
        } catch (IllegalArgumentException | CertificateException e) {
            wire.finish(Protocol.of("pair.no", "reason", "unknown"));
            return;
        }
        CompletableFuture<String> checked = new CompletableFuture<>();
        CompletableFuture<Boolean> approved = new CompletableFuture<>();
        CompletableFuture<JSONObject> hello = new CompletableFuture<>();
        loop.post(() -> {
            hello.complete(listener.myHello());
            String refusal = listener.redeem(first.optString("invite"), first.optString("secret"), request);
            checked.complete(refusal);
            if (refusal.isEmpty()) {
                listener.approve(request).thenAccept(approved::complete);
            }
        });
        try {
            String refusal = checked.get(HELLO_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!refusal.isEmpty()) {
                wire.finish(Protocol.of("pair.no", "reason", refusal));
                return;
            }
            JSONObject me = hello.get();
            wire.write(Protocol.of("pair.wait", "name", me.optString("name"), "device", me.optString("device"), "platform", me.optString("platform")));
            // The person may take a while; the other side leaving ends the question.
            CompletableFuture<Boolean> gone = new CompletableFuture<>();
            wire.waitForever();
            workers.execute(() -> {
                wire.awaitEnd();
                gone.complete(false);
            });
            boolean accepted = (Boolean) CompletableFuture.anyOf(approved, gone).get(APPROVAL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            wire.finish(accepted ? Protocol.of("pair.done") : Protocol.of("pair.no", "reason", "declined"));
        } catch (TimeoutException e) {
            wire.finish(Protocol.of("pair.no", "reason", "declined"));
        } catch (InterruptedException | ExecutionException e) {
            wire.abort();
        } finally {
            loop.post(() -> listener.approvalOver(request.id));
        }
    }

    private static String nameOr(String name, String other) {
        String clean = Protocol.cleanName(name);
        return clean.isEmpty() ? other : clean;
    }

    /** One attempt to use an invitation, which the person may give up. */
    final class Redeeming {
        private volatile Wire wire;
        private volatile boolean cancelled;

        void cancel() {
            cancelled = true;
            Wire open = wire;
            if (open != null) {
                open.abort();
            }
        }

        /** The device to trust. Blocks: never on the loop. {@code waiting} hears who answered while that person decides. */
        PairRequest redeem(Protocol.Invite invite, JSONObject hello, Waiting waiting) throws PairFailed {
            if (invite.device().equals(identity.id)) {
                throw new PairFailed("own");
            }
            String reason = "unreachable";
            for (String address : invite.addresses()) {
                Protocol.Address target = Protocol.Address.of(address);
                if (target == null || cancelled) {
                    continue;
                }
                try {
                    wire = Wire.dial(target, Identity.redeeming(invite.device()));
                } catch (IOException | GeneralSecurityException e) {
                    // Another device that answers there learns nothing of the invitation.
                    reason = causedBy(e, CertificateException.class) ? "interrupted" : reason;
                    continue;
                }
                try {
                    if (cancelled) {
                        break; // before the wire was here to be closed
                    }
                    return ask(invite, address, hello, waiting);
                } catch (IOException | Protocol.Refused e) {
                    reason = "interrupted";
                } finally {
                    wire.close();
                }
            }
            throw new PairFailed(reason);
        }

        private PairRequest ask(Protocol.Invite invite, String address, JSONObject hello, Waiting waiting) throws IOException, Protocol.Refused, PairFailed {
            JSONObject request = Protocol.of("pair", "invite", invite.id(), "secret", invite.secret(), "cert", Base64.getEncoder().encodeToString(identity.certificate));
            for (String field : new String[]{"v", "min", "name", "device", "platform", "port", "addrs"}) {
                Protocol.put(request, field, hello.opt(field));
            }
            wire.write(request);
            JSONObject answer = wire.readKnown(HELLO_TIMEOUT_MS);
            if (answer.optString("t").equals("pair.wait")) {
                JSONObject who = answer;
                waiting.answered(who);
                answer = wire.readKnown(APPROVAL_TIMEOUT_MS + HELLO_TIMEOUT_MS);
                if (answer.optString("t").equals("pair.done")) {
                    LinkedHashSet<String> addresses = new LinkedHashSet<>();
                    addresses.add(address);
                    addresses.addAll(invite.addresses());
                    return new PairRequest(invite.device(), wire.certificate(), nameOr(who.optString("name"), invite.name()),
                            Protocol.cleanName(who.optString("device")), who.optString("platform"), new ArrayList<>(addresses));
                }
            }
            if (answer.optString("t").equals("pair.no")) {
                throw new PairFailed(answer.optString("reason"));
            }
            throw new Protocol.Refused(answer.optString("t"));
        }
    }

    void onWorker(Runnable work) {
        workers.execute(work);
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException e) {
                LimeLog.info("Players: closed already");
            }
        }
    }

    /** Frames over one TLS socket. */
    private static final class Wire implements java.io.Closeable {
        private final Socket raw;
        private final SSLSocket socket;
        private final DataInputStream in;
        private final OutputStream out;

        private Wire(Socket raw, SSLSocket socket) throws IOException {
            this.raw = raw;
            this.socket = socket;
            this.in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            this.out = socket.getOutputStream();
        }

        static Wire dial(Protocol.Address target, javax.net.ssl.SSLContext context) throws IOException {
            Socket raw = new Socket();
            try {
                raw.connect(new InetSocketAddress(target.host(), target.port()), CONNECT_TIMEOUT_MS);
                return shake(raw, context, true);
            } catch (IOException e) {
                closeQuietly(raw);
                throw e;
            }
        }

        static Wire answer(Socket raw, javax.net.ssl.SSLContext context) throws IOException {
            return shake(raw, context, false);
        }

        private static Wire shake(Socket raw, javax.net.ssl.SSLContext context, boolean dialing) throws IOException {
            raw.setTcpNoDelay(true);
            SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(raw, raw.getInetAddress().getHostAddress(), raw.getPort(), true);
            socket.setSoTimeout(HELLO_TIMEOUT_MS);
            socket.setUseClientMode(dialing);
            if (!dialing) {
                socket.setWantClientAuth(true);
            }
            List<String> versions = new ArrayList<>();
            for (String version : socket.getSupportedProtocols()) {
                if (version.equals("TLSv1.2") || version.equals("TLSv1.3")) {
                    versions.add(version);
                }
            }
            socket.setEnabledProtocols(versions.toArray(new String[0]));
            socket.startHandshake();
            return new Wire(raw, socket);
        }

        String host() {
            String host = raw.getInetAddress().getHostAddress();
            int scope = host.indexOf('%');
            return scope < 0 ? host : host.substring(0, scope);
        }

        byte[] certificate() throws IOException {
            try {
                return socket.getSession().getPeerCertificates()[0].getEncoded();
            } catch (CertificateException e) {
                throw new IOException(e);
            }
        }

        /** The device on the other end, or "" when it showed no certificate. */
        String device() throws IOException {
            try {
                return Protocol.deviceId(certificate());
            } catch (SSLPeerUnverifiedException e) {
                return "";
            }
        }

        void write(JSONObject message) throws IOException {
            write(Protocol.encode(message));
        }

        void write(byte[] frame) throws IOException {
            out.write(frame);
            out.flush();
        }

        JSONObject read() throws IOException, Protocol.Refused {
            byte[] body = new byte[Protocol.frameLength(in.readInt())];
            in.readFully(body);
            return Protocol.decode(body);
        }

        JSONObject readKnown(int timeoutMs) throws IOException, Protocol.Refused {
            long until = now() + timeoutMs;
            while (true) {
                socket.setSoTimeout((int) Math.max(1, until - now()));
                JSONObject message = read();
                if (message != null) {
                    return message;
                }
                if (now() >= until) {
                    throw new EOFException("nothing known arrived");
                }
            }
        }

        void waitForever() throws IOException {
            socket.setSoTimeout(0);
        }

        void awaitEnd() {
            try {
                in.read();
            } catch (IOException e) {
                LimeLog.info("Players: the other side left");
            }
        }

        void finish(JSONObject last) throws IOException {
            write(last);
            close();
        }

        @Override
        public void close() {
            closeQuietly(socket);
            closeQuietly(raw);
        }

        /** At once, without a goodbye: also from another thread than the one that is stuck. */
        void abort() {
            closeQuietly(raw);
            closeQuietly(socket);
        }
    }
}
