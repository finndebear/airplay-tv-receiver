package com.github.serezhka.jap2lib;

import com.dd.plist.BinaryPropertyListWriter;
import com.dd.plist.NSObject;
import com.dd.plist.PropertyListParser;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;
import org.bouncycastle.crypto.util.PrivateKeyFactory;
import org.bouncycastle.crypto.util.PrivateKeyInfoFactory;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.crypto.util.PublicKeyFactory;
import org.bouncycastle.crypto.util.SubjectPublicKeyInfoFactory;
import org.bouncycastle.util.encoders.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.curve25519.Curve25519;
import org.whispersystems.curve25519.Curve25519KeyPair;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.Arrays;

class Pairing {

    private static final Logger log = LoggerFactory.getLogger(Pairing.class);

    /**
     * The server's Ed25519 identity keypair. It is a long-lived identity rather than per-session
     * state, so it is generated once for the whole process and shared by every connection. The
     * first generation is expensive (~0.5s: class loading plus the curve's precompute tables), so
     * paying it once keeps it off every handshake. The reference implementation likewise holds a
     * single server keypair.
     */
    private static volatile Identity serverKeyPair;

    private static final class Identity {
        final Ed25519PrivateKeyParameters privateKey;
        final Ed25519PublicKeyParameters publicKey;

        Identity(Ed25519PrivateKeyParameters privateKey) {
            this.privateKey = privateKey;
            this.publicKey = privateKey.generatePublicKey();
        }
    }

    private static byte[] encodedPublicKey(Identity identity) {
        try {
            return SubjectPublicKeyInfoFactory.createSubjectPublicKeyInfo(identity.publicKey).getEncoded();
        } catch (IOException e) {
            throw new IllegalStateException("Could not encode receiver public identity", e);
        }
    }

    private static byte[] cachedInfo;
    private static String receiverName = "AirPlay Receiver";

    static synchronized void initialize(java.io.File directory, String name) throws Exception {
        if (serverKeyPair == null || !name.equals(receiverName)) cachedInfo = null;
        receiverName = name;
        if (serverKeyPair != null) return;
        java.io.File identity = new java.io.File(directory, "airplay-identity");
        if (identity.exists()) {
            try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(identity))) {
                byte[] privateBytes = new byte[in.readUnsignedShort()]; in.readFully(privateBytes);
                byte[] publicBytes = new byte[in.readUnsignedShort()]; in.readFully(publicBytes);
                Ed25519PrivateKeyParameters privateKey = (Ed25519PrivateKeyParameters) PrivateKeyFactory.createKey(privateBytes);
                Ed25519PublicKeyParameters publicKey = (Ed25519PublicKeyParameters) PublicKeyFactory.createKey(publicBytes);
                if (!Arrays.equals(privateKey.generatePublicKey().getEncoded(), publicKey.getEncoded())) {
                    throw new IOException("Receiver identity key pair does not match");
                }
                serverKeyPair = new Identity(privateKey);
            }
        } else {
            Identity generated = new Identity(new Ed25519PrivateKeyParameters(new SecureRandom()));
            java.io.File temporary = new java.io.File(directory, "airplay-identity.tmp");
            try (java.io.DataOutputStream out = new java.io.DataOutputStream(new java.io.FileOutputStream(temporary))) {
                PrivateKeyInfo privateInfo = PrivateKeyInfoFactory.createPrivateKeyInfo(generated.privateKey);
                // Preserve the former PKCS8 version-0 encoding, including for downgrades.
                byte[] priv = new PrivateKeyInfo(privateInfo.getPrivateKeyAlgorithm(),
                        privateInfo.parsePrivateKey()).getEncoded();
                byte[] pub = SubjectPublicKeyInfoFactory.createSubjectPublicKeyInfo(generated.publicKey).getEncoded();
                out.writeShort(priv.length); out.write(priv); out.writeShort(pub.length); out.write(pub);
            }
            if (!temporary.renameTo(identity)) throw new IOException("Could not save receiver identity");
            serverKeyPair = generated;
        }
    }

    static String publicKeyHex() { return Hex.toHexString(serverKeyPair().publicKey.getEncoded()); }
    static String identityId() { return java.util.UUID.nameUUIDFromBytes(encodedPublicKey(serverKeyPair())).toString(); }

    private final Identity keyPair;

    private byte[] edTheirs;
    private byte[] ecdhOurs;
    private byte[] ecdhTheirs;
    private byte[] ecdhSecret;

    private boolean pairVerified;

    Pairing() {
        this.keyPair = serverKeyPair();
    }

    private static Identity serverKeyPair() {
        Identity local = serverKeyPair;
        if (local == null) {
            synchronized (Pairing.class) {
                local = serverKeyPair;
                if (local == null) {
                    local = new Identity(new Ed25519PrivateKeyParameters(new SecureRandom()));
                    serverKeyPair = local;
                }
            }
        }
        return local;
    }

    /** Prepare the immutable /info document on the receiver lifecycle worker. */
    static synchronized byte[] serverInfo() throws Exception {
        if (cachedInfo != null) return cachedInfo;
        com.dd.plist.NSDictionary info;
        try (InputStream input = Pairing.class.getResourceAsStream("/info-response.xml")) {
            info = (com.dd.plist.NSDictionary) PropertyListParser.parse(input);
        }
        info.put("name", receiverName);
        info.put("pi", identityId());
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        BinaryPropertyListWriter.write(bytes, info);
        cachedInfo = bytes.toByteArray();
        return cachedInfo;
    }

    void info(OutputStream out) throws Exception {
        out.write(serverInfo());
    }

    void pairSetup(OutputStream out) throws IOException {
        out.write(keyPair.publicKey.getEncoded());
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    void pairVerify(InputStream request, OutputStream response) throws NoSuchAlgorithmException, NoSuchPaddingException, InvalidAlgorithmParameterException, InvalidKeyException, SignatureException, BadPaddingException, IllegalBlockSizeException, IOException {
        // Authentication belongs to one completed handshake, not to the TCP connection.
        // Invalidate it before even parsing a retry, including a truncated or failed retry.
        pairVerified = false;
        java.io.DataInputStream input = new java.io.DataInputStream(request);
        int flag = input.readUnsignedByte();
        byte[] reserved = new byte[3];
        input.readFully(reserved);
        if (flag == 1) {
            ecdhSecret = null;
            ecdhOurs = null;
            input.readFully(ecdhTheirs = new byte[32]);
            input.readFully(edTheirs = new byte[32]);

            Curve25519 curve25519 = Curve25519.getInstance(Curve25519.BEST);
            Curve25519KeyPair curve25519KeyPair = curve25519.generateKeyPair();

            ecdhOurs = curve25519KeyPair.getPublicKey();
            ecdhSecret = curve25519.calculateAgreement(ecdhTheirs, curve25519KeyPair.getPrivateKey());

            Cipher aesCtr128Encrypt = initCipher();

            byte[] dataToSign = new byte[64];
            System.arraycopy(ecdhOurs, 0, dataToSign, 0, 32);
            System.arraycopy(ecdhTheirs, 0, dataToSign, 32, 32);

            Ed25519Signer signer = new Ed25519Signer();
            signer.init(true, keyPair.privateKey);
            signer.update(dataToSign, 0, dataToSign.length);
            byte[] signature = signer.generateSignature();

            byte[] encryptedSignature = aesCtr128Encrypt.doFinal(signature);

            byte[] responseContent = new byte[ecdhOurs.length + encryptedSignature.length];
            System.arraycopy(ecdhOurs, 0, responseContent, 0, ecdhOurs.length);
            System.arraycopy(encryptedSignature, 0, responseContent, ecdhOurs.length, encryptedSignature.length);

            response.write(responseContent);
        } else {
            if (flag != 0 || ecdhSecret == null || ecdhOurs == null || ecdhTheirs == null || edTheirs == null) {
                throw new IOException("Pair verification has no matching first phase");
            }
            byte[] signature = new byte[64];
            input.readFully(signature);

            Cipher aesCtr128Encrypt = initCipher();

            byte[] sigBuffer = new byte[64];
            aesCtr128Encrypt.update(sigBuffer);
            sigBuffer = aesCtr128Encrypt.doFinal(signature);

            byte[] sigMessage = new byte[64];
            System.arraycopy(ecdhTheirs, 0, sigMessage, 0, 32);
            System.arraycopy(ecdhOurs, 0, sigMessage, 32, 32);

            Ed25519Signer verifier = new Ed25519Signer();
            verifier.init(false, new Ed25519PublicKeyParameters(edTheirs, 0));
            verifier.update(sigMessage, 0, sigMessage.length);
            pairVerified = verifier.verifySignature(sigBuffer);
            log.info("Pair verified: " + pairVerified);
        }
    }

    String senderIdentity() { return pairVerified && edTheirs != null ? Hex.toHexString(edTheirs) : null; }

    boolean isPairVerified() {
        return pairVerified;
    }

    byte[] getSharedSecret() {
        return ecdhSecret;
    }

    private Cipher initCipher() throws NoSuchAlgorithmException, NoSuchPaddingException, InvalidAlgorithmParameterException, InvalidKeyException {
        MessageDigest sha512Digest = MessageDigest.getInstance("SHA-512");
        sha512Digest.update("Pair-Verify-AES-Key".getBytes(StandardCharsets.UTF_8));
        sha512Digest.update(ecdhSecret);
        byte[] sharedSecretSha512AesKey = Arrays.copyOfRange(sha512Digest.digest(), 0, 16);

        sha512Digest.update("Pair-Verify-AES-IV".getBytes(StandardCharsets.UTF_8));
        sha512Digest.update(ecdhSecret);
        byte[] sharedSecretSha512AesIV = Arrays.copyOfRange(sha512Digest.digest(), 0, 16);

        Cipher aesCtr128Encrypt = Cipher.getInstance("AES/CTR/NoPadding");
        aesCtr128Encrypt.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(sharedSecretSha512AesKey, "AES"), new IvParameterSpec(sharedSecretSha512AesIV));
        return aesCtr128Encrypt;
    }
}
