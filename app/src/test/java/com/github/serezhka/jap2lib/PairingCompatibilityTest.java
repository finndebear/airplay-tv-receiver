package com.github.serezhka.jap2lib;

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.util.SubjectPublicKeyInfoFactory;
import org.bouncycastle.util.encoders.Hex;
import org.junit.Test;
import org.whispersystems.curve25519.Curve25519;
import org.whispersystems.curve25519.Curve25519KeyPair;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;

import static org.junit.Assert.*;

public class PairingCompatibilityTest {
    private static Cipher cipher(byte[] secret) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-512");
        sha.update("Pair-Verify-AES-Key".getBytes(StandardCharsets.UTF_8));
        byte[] key = Arrays.copyOf(sha.digest(secret), 16);
        sha.update("Pair-Verify-AES-IV".getBytes(StandardCharsets.UTF_8));
        byte[] iv = Arrays.copyOf(sha.digest(secret), 16);
        Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher;
    }

    @Test public void pairingSignaturesInteroperateWithJdkEd25519() throws Exception {
        Pairing receiver = new Pairing();
        KeyPair sender = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] encoded = sender.getPublic().getEncoded();
        byte[] senderIdentity = Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length);
        Curve25519 curve = Curve25519.getInstance(Curve25519.BEST);
        Curve25519KeyPair ephemeral = curve.generateKeyPair();
        ByteArrayOutputStream request = new ByteArrayOutputStream();
        request.write(new byte[]{1, 0, 0, 0});
        request.write(ephemeral.getPublicKey());
        request.write(senderIdentity);
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        receiver.pairVerify(new ByteArrayInputStream(request.toByteArray()), response);
        assertEquals(96, response.size());
        byte[] receiverEphemeral = Arrays.copyOf(response.toByteArray(), 32);
        byte[] secret = curve.calculateAgreement(receiverEphemeral, ephemeral.getPrivateKey());
        byte[] receiverSignature = cipher(secret).doFinal(Arrays.copyOfRange(response.toByteArray(), 32, 96));
        byte[] publicDer = Hex.decode("302a300506032b6570032100" + Pairing.publicKeyHex());
        Signature verify = Signature.getInstance("Ed25519");
        verify.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(publicDer)));
        verify.update(receiverEphemeral);
        verify.update(ephemeral.getPublicKey());
        assertTrue(verify.verify(receiverSignature));
        Signature sign = Signature.getInstance("Ed25519");
        sign.initSign(sender.getPrivate());
        sign.update(ephemeral.getPublicKey());
        sign.update(receiverEphemeral);
        Cipher phaseTwo = cipher(secret);
        phaseTwo.update(new byte[64]);
        request.reset();
        request.write(new byte[4]);
        request.write(phaseTwo.doFinal(sign.sign()));
        receiver.pairVerify(new ByteArrayInputStream(request.toByteArray()), new ByteArrayOutputStream());
        assertTrue(receiver.isPairVerified());
        assertEquals(Hex.toHexString(senderIdentity), receiver.senderIdentity());
    }

    @Test public void identityFileAndReceiverIdSurviveReload() throws Exception {
        verifyIdentityReload(false);
    }

    @Test public void legacyPkcs8IdentityLoadsWithoutChangingReceiverId() throws Exception {
        verifyIdentityReload(true);
    }

    private static void verifyIdentityReload(boolean legacy) throws Exception {
        synchronized (Pairing.class) {
            Field field = Pairing.class.getDeclaredField("serverKeyPair");
            field.setAccessible(true);
            Object previous = field.get(null);
            Path directory = Files.createTempDirectory("pairing-identity-test");
            try {
                field.set(null, null);
                if (legacy) {
                    // A public test seed, serialized in the former library's RFC 8410 format.
                    Ed25519PrivateKeyParameters key = new Ed25519PrivateKeyParameters(new byte[32], 0);
                    try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(directory.resolve("airplay-identity")))) {
                        byte[] priv = Hex.decode("302e020100300506032b657004220420" + "00".repeat(32));
                        byte[] pub = SubjectPublicKeyInfoFactory.createSubjectPublicKeyInfo(key.generatePublicKey()).getEncoded();
                        out.writeShort(priv.length); out.write(priv);
                        out.writeShort(pub.length); out.write(pub);
                    }
                }
                Pairing.initialize(directory.toFile(), "Test TV");
                String publicKey = Pairing.publicKeyHex(), id = Pairing.identityId();
                byte[] original = Files.readAllBytes(directory.resolve("airplay-identity"));
                try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(original))) {
                    assertEquals("Keep the legacy PKCS8 encoding for rollback compatibility", 48, input.readUnsignedShort());
                }
                field.set(null, null);
                Pairing.initialize(directory.toFile(), "Test TV");
                assertEquals(publicKey, Pairing.publicKeyHex());
                assertEquals(id, Pairing.identityId());
                assertArrayEquals(original, Files.readAllBytes(directory.resolve("airplay-identity")));
            } finally {
                field.set(null, previous);
                Files.deleteIfExists(directory.resolve("airplay-identity"));
                Files.deleteIfExists(directory.resolve("airplay-identity.tmp"));
                Files.delete(directory);
            }
        }
    }
}
