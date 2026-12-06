package hu.droidvideo;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.*;
import javax.security.auth.x500.X500Principal;

/** Private Android-keystore TLS key. Pairing pins its SHA-256 certificate or verifies a channel-bound 6-digit PIN. */
final class WifiSecurity {
    final SSLContext context;
    final String fingerprint;
    final String token;
    private final SecureRandom random = new SecureRandom();
    private String pin;
    private int failedAttempts;

    WifiSecurity() throws Exception {
        String alias = "droidvideo-wifi-v1";
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(alias)) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
            generator.initialize(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(2048).setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1, KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                .setCertificateSubject(new X500Principal("CN=DroidVideo"))
                .setCertificateNotBefore(new Date(0)).setCertificateNotAfter(new Date(4102444800000L)).build());
            generator.generateKeyPair();
        }
        PrivateKey key = (PrivateKey) store.getKey(alias, null);
        X509Certificate certificate = (X509Certificate) store.getCertificate(alias);
        fingerprint = hex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
        byte[] secret = new byte[16];
        random.nextBytes(secret);
        token = hex(secret);
        pin = generatePin();
        X509ExtendedKeyManager manager = new X509ExtendedKeyManager() {
            public String[] getClientAliases(String t, Principal[] p) { return null; }
            public String chooseClientAlias(String[] t, Principal[] p, Socket s) { return null; }
            public String[] getServerAliases(String t, Principal[] p) { return t.equals("RSA") ? new String[]{alias} : null; }
            public String chooseServerAlias(String t, Principal[] p, Socket s) { return t.equals("RSA") ? alias : null; }
            public X509Certificate[] getCertificateChain(String a) { return new X509Certificate[]{certificate}; }
            public PrivateKey getPrivateKey(String a) { return key; }
        };
        context = SSLContext.getInstance("TLS");
        context.init(new KeyManager[]{manager}, null, random);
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
        // TLS 1.2 works with Android-keystore RSA keys on all supported releases.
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
