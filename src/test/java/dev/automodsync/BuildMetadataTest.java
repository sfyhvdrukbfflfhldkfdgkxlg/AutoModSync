package dev.automodsync;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlParser;
import org.apache.maven.artifact.versioning.DefaultArtifactVersion;
import org.apache.maven.artifact.versioning.VersionRange;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BuildMetadataTest {
    /** Read processResources output, ignoring descriptors bundled by other mods on the classpath. */
    private static UnmodifiableConfig descriptor() throws IOException {
        var resources = BuildTarget.class.getClassLoader().getResources("META-INF/neoforge.mods.toml");
        while (resources.hasMoreElements()) {
            try (var in = new InputStreamReader(resources.nextElement().openStream(), StandardCharsets.UTF_8)) {
                var toml = new TomlParser().parse(in);
                List<UnmodifiableConfig> mods = toml.getOrElse("mods", List.of());
                for (var mod : mods) {
                    if ("automodsync".equals(mod.get("modId"))) {
                        assertEquals(BuildTarget.VERSION, mod.get("version"));
                        return toml;
                    }
                }
            }
        }
        return fail("Missing processed META-INF/neoforge.mods.toml for automodsync");
    }

    private static String range(List<UnmodifiableConfig> dependencies, String id) {
        var entries = dependencies.stream().filter(d -> id.equals(d.get("modId"))).toList();
        assertEquals(1, entries.size(), id);
        var entry = entries.getFirst();
        assertEquals("required", entry.get("type"));
        assertEquals("BOTH", entry.get("side"));
        return entry.get("versionRange");
    }

    @Test void processedDescriptorRestrictsGameAndAcceptsSupportedNeoForgeBuilds() throws Exception {
        List<UnmodifiableConfig> dependencies = descriptor().get("dependencies.automodsync");
        assertNotNull(dependencies);
        String gameSpec = range(dependencies, "minecraft");
        assertEquals("[" + BuildTarget.MINECRAFT + "]", gameSpec);
        var game = VersionRange.createFromVersionSpec(gameSpec);
        assertTrue(game.containsVersion(new DefaultArtifactVersion(BuildTarget.MINECRAFT)));
        for (String candidate : List.of("1.21", "1.21.1", "1.21.2", "1.21.11", "26.1", "26.1.2", "26.4")) {
            assertEquals(BuildTarget.MINECRAFT.equals(candidate),
                    game.containsVersion(new DefaultArtifactVersion(candidate)), candidate);
        }

        var loader = VersionRange.createFromVersionSpec(range(dependencies, "neoforge"));
        assertTrue(loader.containsVersion(new DefaultArtifactVersion(BuildTarget.NEOFORGE)));
        if ("1.21.1".equals(BuildTarget.MINECRAFT)) {
            for (String version : List.of("21.1.265", "21.1.266", "21.1.267", "21.1.268")) {
                assertTrue(loader.containsVersion(new DefaultArtifactVersion(version)), version);
            }
            assertFalse(loader.containsVersion(new DefaultArtifactVersion("21.1.264")));
            assertFalse(loader.containsVersion(new DefaultArtifactVersion("21.2.0")));
        } else {
            String[] parts = BuildTarget.NEOFORGE.split("\\.");
            String nextSeries = parts[0] + "." + (Integer.parseInt(parts[1]) + 1) + ".0";
            assertFalse(loader.containsVersion(new DefaultArtifactVersion(nextSeries)), nextSeries);
            assertFalse(loader.containsVersion(new DefaultArtifactVersion("0.0.0")));
        }
    }
}
