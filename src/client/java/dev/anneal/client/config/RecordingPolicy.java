package dev.anneal.client.config;

/** Launch constraints remain fixed while settings changes are compared with the running recorder. */
public record RecordingPolicy(boolean allowed, boolean forcedDeveloper, boolean guidedTest) {
    public boolean enabled(boolean developerCommands, boolean recordSessions) {
        return allowed && (forcedDeveloper || developerCommands) && (recordSessions || guidedTest);
    }
}
