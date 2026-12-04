package dev.anneal.client.update;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * The public half of Anneal's release signing key (Ed25519). The private key and its protected backups stay outside
 * the repository. The release pipeline signs each update with that key, and the updater installs nothing whose
 * signature does not verify against this public key.
 *
 * <p>The public key is pinned in this source. Key generation and replacement belong to the private release tooling.
 * Builds with a missing or malformed public key refuse update installation.
 * The placeholder remains for initial key setup and parser contracts.
 */
public final class ReleaseKey {
    /** What {@link #PUBLIC_KEY} holds until the real key is set; set-key looks for this exact text. */
    public static final String PLACEHOLDER = "PLACEHOLDER-NO-RELEASE-KEY";

    /** Base64 of the key's X.509 SubjectPublicKeyInfo encoding: 44 bytes, so 60 characters starting with "MCowBQYDK2VwAyEA". */
    public static final String PUBLIC_KEY = "MCowBQYDK2VwAyEAfRjK2u9YOFkS47dKbIokizbD6Cr5POKHYEu6ZHkmMMg=";

    private ReleaseKey() {}

    /** The compiled-in key, or null while the placeholder is in place (or the text is not an Ed25519 public key). */
    public static PublicKey current() {
        return parse(PUBLIC_KEY);
    }

    /** An Ed25519 public key from its Base64 X.509 text, or null for the placeholder or anything malformed. */
    public static PublicKey parse(String base64) {
        if (base64 == null || base64.startsWith(PLACEHOLDER)) return null;
        try {
            var key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(base64)));
            return key.getAlgorithm().equals("EdDSA") || key.getAlgorithm().equals("Ed25519") ? key : null;
        } catch (IllegalArgumentException | java.security.GeneralSecurityException e) {
            return null;
        }
    }
}
