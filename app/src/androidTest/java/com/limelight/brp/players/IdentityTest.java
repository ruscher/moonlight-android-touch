package com.limelight.brp.players;

import static org.junit.Assert.assertEquals;
import static org.junit.Assume.assumeTrue;

import android.os.Build;

import org.junit.After;
import org.junit.Test;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/** Who gets through TLS: every device known here, and nobody in its name. */
public class IdentityTest {
    private static final String[] FRIENDS = {"one", "two", "three"};

    @After
    public void forget() {
        for (String name : FRIENDS) {
            Device.forgetKey("brp-test-" + name);
        }
        Device.forgetKey("brp-test-me");
        Device.forgetKey("brp-test-stranger");
    }

    @Test
    public void eachKnownDeviceIsRecognized() throws Exception {
        assumeTrue(Build.VERSION.SDK_INT >= 26);
        Identity me = Identity.load("brp-test-me"), stranger = Identity.load("brp-test-stranger");
        List<Identity> known = new ArrayList<>();
        List<byte[]> certificates = new ArrayList<>();
        for (String name : FRIENDS) {
            Identity each = Identity.load("brp-test-" + name);
            known.add(each);
            certificates.add(each.certificate);
        }
        for (Identity each : known) {
            assertEquals(each.id, shownTo(me.answering(certificates), each.dialing(me.certificate)));
        }
        assertEquals("refused", shownTo(me.answering(certificates), stranger.dialing(me.certificate)));
        assertEquals("", shownTo(me.answering(certificates), Identity.redeeming(me.id)));
    }

    /** The device the answering side sees, "" for a stranger, or "refused". */
    private static String shownTo(SSLContext answering, SSLContext dialing) throws Exception {
        ExecutorService other = Executors.newSingleThreadExecutor();
        try (SSLServerSocket server = (SSLServerSocket) answering.getServerSocketFactory().createServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setWantClientAuth(true);
            Future<?> dialed = other.submit(() -> {
                try (SSLSocket socket = (SSLSocket) dialing.getSocketFactory().createSocket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
                    socket.setSoTimeout(5000);
                    socket.startHandshake();
                    return socket.getInputStream().read();
                }
            });
            try (SSLSocket socket = (SSLSocket) server.accept()) {
                socket.setSoTimeout(5000);
                socket.startHandshake();
                java.security.cert.Certificate[] shown = socket.getSession().getPeerCertificates();
                return Protocol.deviceId(shown[0].getEncoded());
            } catch (javax.net.ssl.SSLPeerUnverifiedException e) {
                return "";
            } catch (SSLException e) {
                return "refused";
            } finally {
                other.shutdown();
            }
        }
    }
}
