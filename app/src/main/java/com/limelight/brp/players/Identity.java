package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.IOException;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Collection;
import java.util.GregorianCalendar;
import java.util.List;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;
import javax.security.auth.x500.X500Principal;

/**
 * This device's own key, and the TLS contexts made from it.
 *
 * A device is recognized by its self-signed certificate alone: no name, address or
 * private network proves who someone is. The certificate has no useful dates, so a
 * wrong clock never locks two friends out.
 */
@TargetApi(26)
final class Identity {
    /** The name in every player's certificate: only the key tells devices apart. */
    private static final String PEER_NAME = "player.big-remote-play.invalid";
    static final String ALIAS = "brp-players";

    final String id;
    final byte[] certificate;
    private final KeyManager[] presented;

    Identity(X509Certificate own, PrivateKey key) throws GeneralSecurityException {
        certificate = own.getEncoded();
        id = Protocol.deviceId(certificate);
        presented = new KeyManager[]{new OwnKey(own, key)};
    }

    /** The key never leaves Android's key store; it is made on first use, which may take a second. */
    static Identity load(String alias) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(alias)) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
            generator.initialize(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .setCertificateSubject(new X500Principal("CN=" + PEER_NAME))
                    .setCertificateNotBefore(new GregorianCalendar(2020, 0, 1).getTime())
                    .setCertificateNotAfter(new GregorianCalendar(2120, 0, 1).getTime())
                    .build());
            generator.generateKeyPair();
        }
        return new Identity((X509Certificate) store.getCertificate(alias), (PrivateKey) store.getKey(alias, null));
    }

    /** A DER certificate as sent while pairing. */
    static X509Certificate certificate(byte[] der) throws CertificateException {
        return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new java.io.ByteArrayInputStream(der));
    }

    /** Answers known devices, and strangers without a certificate, who may only redeem an invitation. */
    SSLContext answering(Collection<byte[]> trusted) throws GeneralSecurityException, IOException {
        return context(presented, anchors(trusted));
    }

    /** Connects only to the device whose certificate is {@code expected}. */
    SSLContext dialing(byte[] expected) throws GeneralSecurityException, IOException {
        return context(presented, anchors(List.of(expected)));
    }

    /** Connects to the maker of an invitation, known by {@code device} alone, without saying who this is. */
    static SSLContext redeeming(String device) throws GeneralSecurityException {
        return context(null, new TrustManager[]{new Invited(device)});
    }

    private static SSLContext context(KeyManager[] own, TrustManager[] trusted) throws GeneralSecurityException {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(own, trusted, null);
        return context;
    }

    private static TrustManager[] anchors(Collection<byte[]> certificates) throws GeneralSecurityException, IOException {
        KeyStore anchors = KeyStore.getInstance(KeyStore.getDefaultType());
        anchors.load(null);
        for (byte[] each : certificates) {
            anchors.setCertificateEntry(Protocol.deviceId(each), certificate(each));
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(anchors);
        return factory.getTrustManagers();
    }

    /** Accepts exactly the certificate whose hash the invitation names. */
    private static final class Invited implements X509TrustManager {
        private final String device;

        Invited(String device) {
            this.device = device;
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            if (!device.equals(Protocol.deviceId(chain[0].getEncoded()))) {
                throw new CertificateException("another device answered");
            }
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("only for dialing");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }

    /** Shows this device's certificate whatever issuers the other side names: it has none. */
    private static final class OwnKey extends X509ExtendedKeyManager {
        private final PrivateKey key;
        private final X509Certificate[] chain;

        OwnKey(X509Certificate certificate, PrivateKey key) {
            this.key = key;
            this.chain = new X509Certificate[]{certificate};
        }

        private static String forEc(String type) {
            return type.startsWith("EC") ? ALIAS : null;
        }

        @Override
        public String chooseClientAlias(String[] types, Principal[] issuers, Socket socket) {
            for (String type : types) {
                if (forEc(type) != null) {
                    return ALIAS;
                }
            }
            return null;
        }

        @Override
        public String chooseEngineClientAlias(String[] types, Principal[] issuers, SSLEngine engine) {
            return chooseClientAlias(types, issuers, null);
        }

        @Override
        public String chooseServerAlias(String type, Principal[] issuers, Socket socket) {
            return forEc(type);
        }

        @Override
        public String chooseEngineServerAlias(String type, Principal[] issuers, SSLEngine engine) {
            return forEc(type);
        }

        @Override
        public String[] getClientAliases(String type, Principal[] issuers) {
            return new String[]{ALIAS};
        }

        @Override
        public String[] getServerAliases(String type, Principal[] issuers) {
            return new String[]{ALIAS};
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias) {
            return chain;
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            return key;
        }
    }
}
