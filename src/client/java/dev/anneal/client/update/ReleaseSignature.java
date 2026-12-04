package dev.anneal.client.update;

import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * What a release signature covers: format 1 of the signed message. tools/SignRelease.java builds the same bytes, and
 * both sides are tested against tools/release-signing-vectors.json. The message is seven lines in this order, each
 * ending in a single "\n", ASCII only:
 * <pre>
 * anneal-release-signature-1
 * version=0.2.0+mc26.3
 * minecraft=26.3
 * channel=stable
 * file=anneal-0.2.0+mc26.3.jar
 * size=1234567
 * sha256=&lt;64 lowercase hex digits&gt;
 * </pre>
 * Every value has a strict character set without "\n", so the encoding is unambiguous. The signature is Ed25519 over
 * these bytes, sent as Base64 (64 bytes). The jar URL and the notes link are not signed: the size and the SHA-256 pin
 * the jar's content wherever it is downloaded from.
 */
public final class ReleaseSignature {
    public static final String TAG = "anneal-release-signature-1";

    static final Pattern VERSION = Pattern.compile("[0-9A-Za-z.+-]{5,128}");
    static final Pattern MINECRAFT = Pattern.compile("[0-9A-Za-z._-]{1,32}");
    /** A plain file name in the mods folder: no directories, never hidden, never another mod's name. */
    static final Pattern FILE = Pattern.compile("anneal-[0-9A-Za-z._+-]{1,116}\\.jar");
    static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    /** Larger downloads are refused: Anneal's jar is a few megabytes. */
    public static final long MAX_SIZE = 256L << 20;

    /** The signed fields of one release. */
    public record Fields(String version, String minecraft, String channel, String file, long size, String sha256) {}

    private ReleaseSignature() {}

    /** Null when the fields can be signed, else what is wrong with them. Both sides refuse the same fields. */
    public static String problem(Fields f) {
        if (f.version() == null || !VERSION.matcher(f.version()).matches() || ReleaseVersion.parse(f.version()) == null)
            return "version \"" + f.version() + "\" is not an Anneal version";
        if (f.minecraft() == null || !MINECRAFT.matcher(f.minecraft()).matches()) return "minecraft \"" + f.minecraft() + "\" is not a Minecraft version";
        if (!"stable".equals(f.channel()) && !"preview".equals(f.channel())) return "channel \"" + f.channel() + "\" is not stable or preview";
        if (f.file() == null || !FILE.matcher(f.file()).matches()) return "file \"" + f.file() + "\" is not a plain anneal-*.jar file name";
        if (f.size() <= 0 || f.size() > MAX_SIZE) return "size " + f.size() + " is out of range";
        if (f.sha256() == null || !SHA256.matcher(f.sha256()).matches()) return "sha256 is not 64 lowercase hex digits";
        return null;
    }

    /** The exact bytes that are signed. Throws IllegalArgumentException for fields {@link #problem} refuses. */
    public static byte[] message(Fields f) {
        String problem = problem(f);
        if (problem != null) throw new IllegalArgumentException(problem);
        String text = TAG + "\n"
            + "version=" + f.version() + "\n"
            + "minecraft=" + f.minecraft() + "\n"
            + "channel=" + f.channel() + "\n"
            + "file=" + f.file() + "\n"
            + "size=" + f.size() + "\n"
            + "sha256=" + f.sha256() + "\n";
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    /** True only when {@code signature} is a valid Base64 Ed25519 signature of these fields by {@code key}. */
    public static boolean verify(PublicKey key, Fields f, String signature) {
        if (key == null || signature == null || problem(f) != null) return false;
        try {
            byte[] sig = Base64.getDecoder().decode(signature);
            if (sig.length != 64) return false;
            var v = Signature.getInstance("Ed25519");
            v.initVerify(key);
            v.update(message(f));
            return v.verify(sig);
        } catch (IllegalArgumentException | java.security.GeneralSecurityException e) {
            return false;
        }
    }
}
