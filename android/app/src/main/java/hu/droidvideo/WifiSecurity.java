package hu.droidvideo;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.*;
import javax.security.auth.x500.X500Principal;

/** Private Android-keystore TLS key. Pairing pins its SHA-256 certificate or verifies a channel-bound 6-digit PIN. */
final class WifiSecurity {
    private static final String LEGACY_ALIAS = "droidvideo-wifi-v1";
    private static final String EC_ALIAS = "droidvideo-wifi-ec-v2";
    private static final String RSA_ALIAS = "droidvideo-wifi-rsa-v2";

    final SSLContext context;
    final String fingerprint;
    final String token;
    private final SecureRandom random = new SecureRandom();
    private String pin;
    private int failedAttempts;

    private static final class Identity {
        final SSLContext context;
        final X509Certificate certificate;
        Identity(SSLContext context, X509Certificate certificate) {
            this.context = context;
            this.certificate = certificate;
        }
    }

    WifiSecurity() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        // Remove the older RSA key created without DIGEST_NONE (incompatible with Conscrypt TLS upcalls).
        try { if (store.containsAlias(LEGACY_ALIAS)) store.deleteEntry(LEGACY_ALIAS); } catch (Exception ignored) {}

        Identity identity;
        Exception ecError = null;
        try {
            identity = createAndVerifyIdentity(store, EC_ALIAS, true);
        } catch (Exception e) {
            ecError = e;
            try { store.deleteEntry(EC_ALIAS); } catch (Exception ignored) {}
            try {
                identity = createAndVerifyIdentity(store, RSA_ALIAS, false);
            } catch (Exception rsaError) {
                rsaError.addSuppressed(ecError);
                throw rsaError;
            }
        }

        context = identity.context;
        fingerprint = hex(MessageDigest.getInstance("SHA-256").digest(identity.certificate.getEncoded()));
        byte[] secret = new byte[16];
        random.nextBytes(secret);
        token = hex(secret);
        pin = generatePin();
    }

    private Identity createAndVerifyIdentity(KeyStore store, String alias, boolean ec) throws Exception {
        if (!store.containsAlias(alias)) generateKey(alias, ec);
        try {
            return buildVerifiedIdentity(store, alias, ec);
        } catch (Exception first) {
            // Regenerate once in case a previous OS update invalidated the hardware key.
            try { store.deleteEntry(alias); } catch (Exception ignored) {}
            generateKey(alias, ec);
            return buildVerifiedIdentity(store, alias, ec);
        }
    }

    private static void generateKey(String alias, boolean ec) throws Exception {
        if (ec) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
            // DIGEST_NONE is required by Android Conscrypt's CryptoUpcalls (NONEwithECDSA) during TLS 1.2 handshakes.
            generator.initialize(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setCertificateSubject(new X500Principal("CN=DroidVideo"))
                .setCertificateNotBefore(new Date(0))
                .setCertificateNotAfter(new Date(4102444800000L))
                .build());
            generator.generateKeyPair();
        } else {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
            generator.initialize(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA1, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE, KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1, KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                .setCertificateSubject(new X500Principal("CN=DroidVideo"))
                .setCertificateNotBefore(new Date(0))
                .setCertificateNotAfter(new Date(4102444800000L))
                .build());
            generator.generateKeyPair();
        }
    }

    private Identity buildVerifiedIdentity(KeyStore store, String alias, boolean ec) throws Exception {
        PrivateKey key = (PrivateKey) store.getKey(alias, null);
        X509Certificate certificate = (X509Certificate) store.getCertificate(alias);
        if (key == null || certificate == null) throw new IllegalStateException("Keystore entry missing");

        X509ExtendedKeyManager manager = new X509ExtendedKeyManager() {
            private boolean matches(String t) {
                if (t == null) return false;
                return ec ? (t.equals("EC") || t.startsWith("EC_")) : t.equals("RSA");
            }
            public String[] getClientAliases(String t, Principal[] p) { return null; }
            public String chooseClientAlias(String[] t, Principal[] p, Socket s) { return null; }
            public String[] getServerAliases(String t, Principal[] p) { return matches(t) ? new String[]{alias} : null; }
            public String chooseServerAlias(String t, Principal[] p, Socket s) { return matches(t) ? alias : null; }
            public String chooseEngineServerAlias(String t, Principal[] p, SSLEngine e) { return matches(t) ? alias : null; }
            public X509Certificate[] getCertificateChain(String a) { return new X509Certificate[]{certificate}; }
            public PrivateKey getPrivateKey(String a) { return key; }
        };

        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(new KeyManager[]{manager}, null, random);
        verifyLoopbackTls(ctx, certificate);
        return new Identity(ctx, certificate);
    }

    /** Self-test TLS 1.2 handshake locally so incompatible keystore parameters are caught immediately. */
    private void verifyLoopbackTls(SSLContext serverCtx, X509Certificate expectedCert) throws Exception {
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, null);
        trustStore.setCertificateEntry("self", expectedCert);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        SSLContext clientCtx = SSLContext.getInstance("TLS");
        clientCtx.init(null, tmf.getTrustManagers(), random);

        AtomicReference<Throwable> serverFailure = new AtomicReference<>();
        try (SSLServerSocket server = (SSLServerSocket) serverCtx.getServerSocketFactory()
                .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setEnabledProtocols(new String[]{"TLSv1.2"});
            server.setSoTimeout(3000);
            int port = server.getLocalPort();
            Thread accept = new Thread(() -> {
                try (SSLSocket peer = (SSLSocket) server.accept()) {
                    peer.setSoTimeout(3000);
                    peer.startHandshake();
                } catch (Throwable t) {
                    serverFailure.set(t);
                }
            }, "tls-selftest");
            accept.start();
            try (SSLSocket client = (SSLSocket) clientCtx.getSocketFactory().createSocket("127.0.0.1", port)) {
                client.setEnabledProtocols(new String[]{"TLSv1.2"});
                client.setSoTimeout(3000);
                client.startHandshake();
                X509Certificate peerCert = (X509Certificate) client.getSession().getPeerCertificates()[0];
                if (!MessageDigest.isEqual(peerCert.getEncoded(), expectedCert.getEncoded())) {
                    throw new IllegalStateException("TLS self-test certificate mismatch");
                }
            } finally {
                accept.join(3000);
            }
            if (serverFailure.get() != null) {
                throw new IllegalStateException("TLS self-test server failed", serverFailure.get());
            }
        }
    }

    private String generatePin() {
        return String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
    }

    synchronized String pin() {
        return pin;
    }

    synchronized String formattedPin() {
        return pin.substring(0, 3) + " " + pin.substring(3);
    }

    /** Channel-bound PIN check: proof = HMAC-SHA256(pin, "DroidVideo-Pair|" + certFingerprint + "|" + nonce). */
    synchronized boolean verifyPin(String nonce, String proofHex) {
        if (nonce == null || proofHex == null || nonce.length() < 16 || nonce.length() > 64 || proofHex.length() != 64) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pin.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
            String message = "DroidVideo-Pair|" + fingerprint + "|" + nonce;
            String expected = hex(mac.doFinal(message.getBytes(StandardCharsets.US_ASCII)));
            boolean ok = MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.US_ASCII),
                proofHex.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII)
            );
            if (ok) {
                failedAttempts = 0;
                return true;
            }
            if (++failedAttempts >= 5) {
                pin = generatePin();
                failedAttempts = 0;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    ServerSocket listen(int port) throws Exception {
        SSLServerSocket server = (SSLServerSocket) context.getServerSocketFactory().createServerSocket(port, 4, InetAddress.getByName("0.0.0.0"));
        // TLS 1.2 works with Android-keystore ECDSA/RSA keys across Android 7–16+.
        server.setEnabledProtocols(new String[]{"TLSv1.2"});
        return server;
    }

    String link(String ip) { return "droidvideo://" + ip + "?key=" + token + "&fp=" + fingerprint; }

    static String hex(byte[] bytes) {
        StringBuilder s = new StringBuilder();
        for (byte b : bytes) s.append(String.format(Locale.ROOT, "%02x", b & 255));
        return s.toString();
    }
}
