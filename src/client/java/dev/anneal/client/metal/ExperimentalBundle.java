package dev.anneal.client.metal;

/** Build profile for the native terrain engine and its retained candidates. */
public final class ExperimentalBundle {
    public static final boolean ENABLED=!dev.anneal.BuildProfile.DEVELOPMENT||"1".equals(System.getenv("ANNEAL_NATIVE_BUNDLE"));
    private ExperimentalBundle() {}
    static boolean option(String name) {
        String explicit=dev.anneal.BuildProfile.DEVELOPMENT?System.getenv(name):null;
        return explicit==null?ENABLED:"1".equals(explicit);
    }
}
