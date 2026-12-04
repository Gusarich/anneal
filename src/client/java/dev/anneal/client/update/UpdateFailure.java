package dev.anneal.client.update;

import java.io.IOException;

/**
 * Why an update did not install. Each problem has a sentence in the language file, {@code anneal.update.error.<name in
 * lower case>}, which may show {@link #detail} in place of %s.
 */
public final class UpdateFailure extends IOException {
    public enum Problem {
        /** This build carries the placeholder instead of the release key, so it can verify nothing. */
        NO_KEY,
        BAD_SIGNATURE,
        /** The download link is neither HTTPS nor this Mac. */
        INSECURE_LINK,
        /** detail: the HTTP status. */
        HTTP_STATUS,
        /** detail: what the network layer said. */
        NETWORK,
        STALLED,
        TOO_LARGE,
        /** detail: bytes received. The partial file is kept, so the next try resumes. */
        INCOMPLETE,
        CHECKSUM,
        /** Anneal was not loaded from a jar file in a folder, so there is no file to replace. */
        NOT_A_JAR,
        /** detail: what the file system said about the download (the staging folder). */
        WRITE_FAILED,
        /** detail: what the file system said. The new jar could not be put into the mods folder; nothing changed there. */
        MOVE_FAILED,
        /** detail: what the file system said. The new jar was removed again; the old one is untouched. */
        OLD_JAR_STUCK,
        /** detail: the extra jar's path. Removing the old jar and then the new one both failed. */
        TWO_JARS
    }

    private final Problem problem;
    private final String detail;

    public UpdateFailure(Problem problem, String detail) {
        super(problem + (detail == null || detail.isEmpty() ? "" : ": " + detail));
        this.problem = problem;
        this.detail = detail == null ? "" : detail;
    }

    public Problem problem() { return problem; }

    public String detail() { return detail; }

    /** The language key of this problem's sentence. */
    public String key() {
        return "anneal.update.error." + problem.name().toLowerCase(java.util.Locale.ROOT);
    }
}
