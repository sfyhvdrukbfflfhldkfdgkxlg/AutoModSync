package dev.automodsync;

/** Populated from gradle/targets.json. No game classes are needed to verify a manifest. */
public final class BuildTarget {
    private BuildTarget() {}
    public static final String MINECRAFT = "${minecraft}";
    public static final String NEOFORGE = "${neo}";
    public static final String VERSION = "${modVersion}";
}
