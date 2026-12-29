package com.limelight.brp.players;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.os.ParcelFileDescriptor;

import androidx.test.platform.app.InstrumentationRegistry;

import com.limelight.brp.players.Link.PairRequest;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** A session of its own in the test process, and everything its screens were told. */
final class Device implements Players.Window {
    final String name;
    final Players players;
    final File file;
    private final String keyAlias;
    final List<ChatMessage> arrived = new CopyOnWriteArrayList<>();
    final List<PairRequest> asked = new CopyOnWriteArrayList<>();
    final List<String> codes = new CopyOnWriteArrayList<>();
    /** What was open here and closed by itself. */
    final List<String> ended = new CopyOnWriteArrayList<>();
    final List<String> changed = new CopyOnWriteArrayList<>();
    /** Conversations that had no room for a message. */
    final List<String> full = new CopyOnWriteArrayList<>();
    final Map<String, Picture> pictures = new HashMap<>();
    volatile Overview overview = Overview.empty(Overview.State.OFF);
    volatile CallView call = new CallView();
    volatile Set<String> speaking = Set.of();

    /** The device of {@code name} keeps its key and history between sessions of the same test. */
    Device(String name) {
        this(name, 0);
    }

    Device(String name, int port) {
        this.name = name;
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        file = new File(context.getNoBackupFilesDir(), "test-" + name + ".db");
        keyAlias = "brp-test-" + name;
        players = new Players(context, this, Runnable::run, new Players.Profile(name, name + "'s phone", 0, false), file, port, keyAlias);
    }

    /** Grants {@code permissions} to the program under test, as the person would. */
    static void allow(String... permissions) {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        for (String permission : permissions) {
            String command = "pm grant " + instrumentation.getTargetContext().getPackageName() + " " + permission;
            try (InputStream done = new ParcelFileDescriptor.AutoCloseInputStream(instrumentation.getUiAutomation().executeShellCommand(command))) {
                assertEquals("nothing to complain about", -1, done.read());
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }
    }

    Device start() {
        players.start();
        until("the session starts", () -> overview.state() == Overview.State.ON);
        return this;
    }

    static void forgetKey(String alias) {
        try {
            KeyStore store = KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            store.deleteEntry(alias);
        } catch (GeneralSecurityException | IOException e) {
            throw new AssertionError(e);
        }
    }

    void stop() {
        players.stop();
    }

    /** Its history and its key are gone from this phone. */
    void forget() {
        forgetKey(keyAlias);
        for (String suffix : new String[]{"", "-wal", "-shm", "-journal"}) {
            new File(file.getPath() + suffix).delete();
        }
    }

    String id() {
        return overview.myId();
    }

    boolean online(String device) {
        Overview.PlayerView view = overview.player(device);
        return view != null && view.online();
    }

    void write(String conversation, String text, String replyTo) {
        players.write(conversation, text, replyTo, kept -> assertTrue("stored: " + text, kept));
    }

    List<ChatMessage> messages(String conversation) {
        CountDownLatch read = new CountDownLatch(1);
        List<ChatMessage> messages = new CopyOnWriteArrayList<>();
        players.read(conversation, 0, 50, page -> {
            messages.addAll(page);
            read.countDown();
        });
        try {
            assertTrue(read.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
        return messages;
    }

    String invitation() {
        List<Protocol.Invite> made = new CopyOnWriteArrayList<>();
        players.invite(made::add);
        until("an invitation is made", () -> !made.isEmpty());
        return made.get(0).toUri();
    }

    /** Redeems {@code uri}; the device it belongs to, once the other person accepted. */
    String redeem(String uri) {
        List<String> done = new CopyOnWriteArrayList<>();
        players.acceptInvite(uri, new Players.Redeemed() {
            @Override
            public void waiting(String name, String code) {
                codes.add(code);
            }

            @Override
            public void done(String device, String reason) {
                done.add(reason.isEmpty() ? device : "refused: " + reason);
            }
        });
        until("the invitation is answered", () -> !done.isEmpty());
        return done.get(0);
    }

    void befriend(Device guest) {
        String uri = invitation();
        int before = asked.size();
        Thread accepting = new Thread(() -> {
            until("the request arrives", () -> asked.size() > before);
            players.answerPair(asked.get(asked.size() - 1).id(), true);
        });
        accepting.start();
        assertEquals(id(), guest.redeem(uri));
        assertEquals("both people saw the same code", codes.get(codes.size() - 1), guest.codes.get(0));
        until("they are connected", () -> online(guest.id()) && guest.online(id()));
    }

    interface Condition {
        boolean holds();
    }

    static void until(String what, Condition condition) {
        until(what, 15, condition);
    }

    static void until(String what, int seconds, Condition condition) {
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        while (!condition.holds()) {
            assertTrue("in time: " + what, System.nanoTime() < deadline);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }

    boolean connected(String device) {
        CallView.Member member = call.member(device);
        return member != null && member.link() == CallView.LinkState.CONNECTED;
    }

    @Override
    public void overviewChanged(Overview overview) {
        this.overview = overview;
    }

    @Override
    public void conversationChanged(String conversation) {
        changed.add(conversation);
    }

    @Override
    public void messageArrived(ChatMessage message) {
        arrived.add(message);
    }

    @Override
    public void callChanged(CallView view) {
        call = view;
    }

    @Override
    public void speakingChanged(Set<String> speaking) {
        this.speaking = speaking;
    }

    @Override
    public void pictureChanged(String device, String kind, Picture picture) {
        synchronized (pictures) {
            pictures.put(device + kind, picture);
        }
    }

    Picture picture(String device, String kind) {
        synchronized (pictures) {
            return pictures.get(device + kind);
        }
    }

    @Override
    public void sourceEnded(String kind, String reason) {
        ended.add(kind);
    }

    @Override
    public void storageFailed() {
        throw new AssertionError("the database failed");
    }

    @Override
    public void noRoom(String conversation) {
        full.add(conversation);
    }

    @Override
    public void pairAsked(PairRequest request, String code) {
        codes.add(code);
        asked.add(request);
    }

    @Override
    public void pairGone(String device) {
    }
}
