package dev.anneal.client.update;

import java.security.PublicKey;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * Which release the updater offers, and when it asks for the list. Pure rules, no game and no network.
 *
 * <ul>
 *   <li>Only releases for the player's own Minecraft version. A newer Anneal for another Minecraft version is never
 *   offered or mentioned.</li>
 *   <li>The saved channel chooses stable releases only or both stable and preview releases.
 *   CI and local builds never update.</li>
 *   <li>Only a release newer than the running one, with a valid signature from the release key. The newest such
 *   release wins.</li>
 *   <li>At most one request per UTC day. Aggregate request counts do not identify or count unique players.</li>
 * </ul>
 */
public final class UpdatePolicy {
    private UpdatePolicy() {}

    /** The newest release to offer (null for none), and why each other newer release was passed over (for the log). */
    public record Choice(ReleaseList.Entry offer, List<String> passed) {}

    public static Choice choose(ReleaseVersion installed, String minecraft, boolean previewSetting, ReleaseList list, PublicKey key) {
        var passed = new ArrayList<String>();
        if (installed == null || installed.kind() == ReleaseVersion.Kind.DEVELOPMENT) {
            passed.add("this build (" + installed + ") does not update");
            return new Choice(null, passed);
        }
        if (list == null) return new Choice(null, passed);
        if (!list.minecraft().equals(minecraft)) {
            passed.add("the list is for Minecraft " + list.minecraft() + ", not " + minecraft);
            return new Choice(null, passed);
        }
        if (key == null) {
            passed.add("no release key in this build");
            return new Choice(null, passed);
        }
        boolean previews = previewSetting;
        ReleaseList.Entry best = null;
        for (var e : list.releases()) {
            if (!e.version().newerThan(installed)) continue;
            String why = reject(e, minecraft, previews, key);
            if (why != null) {
                passed.add(e.version() + ": " + why);
                continue;
            }
            if (best == null || e.version().newerThan(best.version())) best = e;
        }
        return new Choice(best, passed);
    }

    /** Null when a newer release may be offered, else the reason it may not. */
    static String reject(ReleaseList.Entry e, String minecraft, boolean previews, PublicKey key) {
        var kind = e.version().kind();
        boolean channelMatches = e.channel().equals("stable") ? kind == ReleaseVersion.Kind.STABLE
            : e.channel().equals("preview") && kind == ReleaseVersion.Kind.PREVIEW;
        if (!channelMatches) return "channel " + e.channel() + " does not match the version";
        if (kind == ReleaseVersion.Kind.PREVIEW && !previews) return "a preview, and previews are off";
        String named = e.version().minecraft();
        if (named != null && !named.equals(minecraft)) return "built for Minecraft " + named;
        if (!ReleaseSignature.verify(key, e.fields(minecraft), e.signature())) return "the signature does not verify";
        return null;
    }

    /** True when the last request was on another UTC day, or there was none. */
    public static boolean due(Instant lastCheck, Instant now) {
        if (lastCheck == null) return true;
        return !lastCheck.atZone(ZoneOffset.UTC).toLocalDate().equals(now.atZone(ZoneOffset.UTC).toLocalDate());
    }
}
