package dev.automodsync.catalog;

import dev.automodsync.Protocol;
import dev.automodsync.BuildTarget;
import dev.automodsync.Protocol.Artifact;
import dev.automodsync.Protocol.Dependency;
import dev.automodsync.catalog.Catalog.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class CatalogTest {
    @TempDir Path dir;
    private static final Scan EMPTY = new Scan(List.of(), List.of());
    private static final String TOML = "META-INF/neoforge.mods.toml";

    @Test void readsPartAndResolvesPropertiesAndClientDependencies() throws Exception {
        var toml = """
            [properties]
            base = "21.1"
            [[mods]]
            modId="world"
            version="${file.jarVersion}"
            [[mods]]
            modId="biomes"
            version="1.0"
            [[dependencies.world]]
            modId="neoforge"
            versionRange="[${file.base},)"
            [[dependencies.biomes]]
            modId="admin"
            side="SERVER"
            [[dependencies.biomes]]
            modId="ui"
            side="CLIENT"
            type="optional"
            """;
        Path path = write("sample.part", toml, Map.of("META-INF/MANIFEST.MF",
                "Manifest-Version: 1.0\r\nImplementation-Version: 1.7.4\r\n\r\n".getBytes(StandardCharsets.UTF_8)));
        var info = Catalog.inspect(path).artifact();
        assertEquals(Map.of("world", "1.7.4", "biomes", "1.0"), info.mods());
        assertEquals(List.of(new Dependency("neoforge","[21.1,)",false),
                new Dependency("ui","*",false,true)), info.dependencies());
        assertEquals(Files.size(path), info.size());
        assertTrue(info.sha256().matches("[a-f0-9]{64}"));
        assertTrue(Catalog.scan(dir).files().isEmpty());
    }

    @Test void malformedAndOversizedArchivesAreNeverPublished() throws Exception {
        Files.writeString(dir.resolve("bad.jar"), "invalid");
        write("one.jar", "[[mods]]\nmodId='../path'", Map.of());
        write("two.jar", " ".repeat(1024*1024+1), Map.of());
        write("three.jar", mod("broken", "1"), Map.of("META-INF/jarjar/metadata.json",
                "{\"jars\":[{\"path\":\"../escape.jar\"}]}".getBytes(StandardCharsets.UTF_8)));
        write("four.jar", mod("dupe","1") + mod("dupe","2"), Map.of());
        write("five.JAR", mod("healthy", "1"), Map.of());
        var scan = Catalog.scan(dir);
        assertEquals(1, scan.files().size());
        assertEquals(5, scan.warnings().size());
        assertEquals("healthy", scan.files().getFirst().artifact().mods().keySet().iterator().next());
    }

    @Test void annotationsAndAdminPolicyCannotBypassDenials() throws Exception {
        write("a.jar", mod("servermod","1"), Map.of("Server.class", annotation("servermod","DEDICATED_SERVER")));
        write("b.jar", mod("clientmod","1"), Map.of("Client.class", annotation("clientmod","CLIENT")));
        write("c.jar", mod("bothmod","1"), Map.of("Base.class", annotation("bothmod", null),
                "Client.class", annotation("bothmod","CLIENT")));
        write("d.jar", mod("unknown","1"), Map.of());
        write("e.jar", mod("forbidden","1"), Map.of());
        write("f.jar", mod("automodsync","1"), Map.of());
        write("g.jar", mod("adminmod","1"), Map.of());
        write("h.jar", mod("shared","1") + mod("hidden","1"), Map.of());
        var scan = Catalog.scan(dir);
        assertEquals(8, scan.files().size());
        var none = Catalog.publish(scan, policy(Set.of()));
        assertTrue(none.files().isEmpty());
        assertEquals("server-only (@Mod)", none.classifications().get("servermod"));
        assertEquals("client-only (unpublished)", none.classifications().get("clientmod"));
        assertEquals("admin review required", none.classifications().get("unknown"));
        var policy = new Policy(Set.of("clientmod","bothmod","shared"), Set.of("forbidden"),
                Set.of("forbidden","servermod","automodsync","adminmod"), Set.of("adminmod"), Set.of(), Set.of());
        var published = Catalog.publish(scan, policy);
        assertEquals(2, published.files().size());
        assertEquals("optional", published.classifications().get("clientmod"));
        assertEquals("required", published.classifications().get("bothmod"));
        assertEquals("protected", published.classifications().get("automodsync"));
        assertEquals("blacklisted", published.classifications().get("forbidden"));
        assertEquals("admin review required", published.classifications().get("shared"));
    }

    @Test void bulkWhitelistApprovesOnlyReviewedSidesAndRejectsWholeBlockedJars() throws Exception {
        for (String id : List.of("bothmod", "blocked", "backend", "automodsync", "already", "forced", "optional")) {
            write(id + ".jar", mod(id,"1"), Map.of("Base.class", annotation(id,null)));
        }
        write("gui.jar", mod("uimod","1"), Map.of("Gui.class", annotation("uimod","CLIENT")));
        write("server.jar", mod("servermod","1"), Map.of("Server.class", annotation("servermod","DEDICATED_SERVER")));
        write("unknown.jar", mod("unknown","1"), Map.of());
        write("bundle.jar", mod("one","1") + mod("two","1"), Map.of(
                "One.class", annotation("one",null), "Two.class", annotation("two",null)));
        write("partial.jar", mod("known","1") + mod("unclear","1"), Map.of("Known.class", annotation("known",null)));
        for (String version : List.of("1","2")) {
            write("duplicate" + version + ".jar", mod("dupe",version), Map.of("Base.class", annotation("dupe",null)));
        }
        var scan = Catalog.scan(dir);
        assertTrue(scan.warnings().isEmpty());
        var policy = new Policy(Set.of("already"), Set.of("blocked"), Set.of("forced"),
                Set.of("backend"), Set.of(), Set.of("optional"));
        var batch = Catalog.bulkWhitelist(scan, policy);
        assertEquals(Set.of("bothmod", "uimod", "one", "two"), batch.added());
        var approved = new HashSet<>(policy.whitelist());
        approved.addAll(batch.added());
        var updated = new Policy(approved, policy.blacklist(), policy.forced(), policy.serverOnly(),
                policy.clientOnly(), policy.optional());
        assertTrue(Catalog.bulkWhitelist(scan, updated).added().isEmpty());
        var publication = batch.publication();
        assertEquals(Catalog.publish(scan, updated), publication);
        assertEquals(6, publication.files().size());
        assertEquals("required", publication.classifications().get("bothmod"));
        assertEquals("optional", publication.classifications().get("uimod"));
        assertEquals("optional", publication.classifications().get("optional"));
        assertEquals("forced", publication.classifications().get("forced"));
    }

    @Test void bulkWhitelistChecksNestedSidesWithoutAuthorizingStandaloneLibraries() throws Exception {
        for (String id : List.of("bothlib", "hiddenlib", "blockedlib", "serverlib")) {
            String parent = "pack_" + id;
            var nested = new HashMap<String,byte[]>();
            nested.put(TOML, mod(id,"1").getBytes(StandardCharsets.UTF_8));
            if (!id.equals("hiddenlib")) {
                nested.put("Inner.class", annotation(id, id.equals("serverlib") ? "DEDICATED_SERVER" : null));
            }
            write(parent + ".jar", mod(parent,"1"), Map.of("Outer.class", annotation(parent,null),
                    "META-INF/jarjar/metadata.json",
                    "{\"jars\":[{\"path\":\"META-INF/jarjar/inner.jar\"}]}".getBytes(StandardCharsets.UTF_8),
                    "META-INF/jarjar/inner.jar", archive(nested)));
        }
        var scan = Catalog.scan(dir);
        assertEquals(4, scan.files().size());
        var policy = new Policy(Set.of(), Set.of("blockedlib"), Set.of(), Set.of(), Set.of(), Set.of());
        var batch = Catalog.bulkWhitelist(scan, policy);
        assertEquals(Set.of("pack_bothlib"), batch.added());
        assertEquals(1, batch.publication().files().size());
        assertEquals(Map.of("bothlib","1"), batch.publication().files().getFirst().artifact().provides());
    }

    @Test void mergesNestedModVersionsAndEnforcesEmbeddedBlacklist() throws Exception {
        var entries = Map.of("META-INF/jarjar/metadata.json",
                "{\"jars\":[{\"path\":\"META-INF/jarjar/lib.jar\"}]}".getBytes(StandardCharsets.UTF_8),
                "META-INF/jarjar/lib.jar", archive(Map.of(TOML,
                        mod("library", "2.3").getBytes(StandardCharsets.UTF_8))));
        var path = write("large.jar", mod("pack","2") + """
                [[dependencies.pack]]
                modId="library"
                versionRange="[2,3)"
                """, entries);
        Artifact pack = Catalog.inspect(path).artifact();
        assertEquals(Map.of("library","2.3"), pack.provides());
        var scan = Catalog.scan(dir);
        var allow = Catalog.publish(scan, policy(Set.of("pack")));
        assertEquals(1, allow.files().size());
        assertTrue(allow.warnings().isEmpty());
        assertTrue(Catalog.plan(EMPTY, List.of(pack), Set.of()).conflicts().isEmpty());
        var deny = new Policy(Set.of("pack"), Set.of("library"), Set.of(), Set.of(), Set.of(), Set.of());
        assertTrue(Catalog.publish(scan, deny).files().isEmpty());
    }

    @Test void missingDependencyDoesNotGrantDistributionRights() throws Exception {
        write("main.jar", mod("entry","1") + """
                [[dependencies.entry]]
                modId="library"
                versionRange="[1,2)"
                """, Map.of());
        write("private-file-name.jar", mod("library","1.4"), Map.of());
        var scan = Catalog.scan(dir);
        var result = Catalog.publish(scan, policy(Set.of("entry")));
        assertEquals(1, result.files().size());
        assertEquals(List.of("entry requires library (unpublished)"), result.warnings());
        var remote = result.files().stream().map(Local::artifact).toList();
        var absent = Catalog.plan(EMPTY, remote, Set.of());
        assertEquals(1, absent.conflicts().size());
        assertTrue(absent.conflicts().getFirst().contains("missing"));
        assertTrue(Catalog.plan(EMPTY, remote, Set.of(), Map.of("library","1.2")).conflicts().isEmpty());
        var approved = new Policy(Set.of("entry"), Set.of(), Set.of(), Set.of(), Set.of(), Set.of("library"));
        var complete = Catalog.publish(scan, approved);
        assertEquals(2, complete.files().size());
        assertTrue(complete.files().stream().noneMatch(local -> local.artifact().optional()));
        assertTrue(complete.warnings().isEmpty());
        Protocol.validate(new Protocol.Manifest(Protocol.VERSION,"Example",1234L,"",
                complete.files().stream().map(Local::artifact).toList(), complete.warnings()));
    }

    @Test void cyclicOptionalDependenciesAreClosedOnceOnlyAfterSelection() {
        var map = artifact("mapmod","1","a",true,new Dependency("libmod","*",false));
        var lib = artifact("libmod","1","b",true,new Dependency("mapmod","*",false));
        var list = List.of(map,lib);
        assertTrue(Catalog.plan(EMPTY, list, Set.of()).changes().isEmpty());
        var plan = Catalog.plan(EMPTY, list, Set.of("a"));
        assertEquals(2,plan.changes().size());
        assertTrue(plan.conflicts().isEmpty());
    }

    @Test void classifiesUpgradeDowngradeSameVersionReplacementAndPreservesExtras() {
        var local = local(artifact("alpha","1.9","a",false), artifact("beta","3","b",false),
                artifact("gamma","1","c",false), artifact("delta","1","d",false), artifact("extra","7","e",false));
        var remote = List.of(artifact("alpha","1.10","aa",false), artifact("beta","2.1","bb",false),
                artifact("gamma","1","cc",false), artifact("delta","1","d",false), artifact("newmod","1","ff",false));
        var plan = Catalog.plan(local, remote, Set.of());
        assertEquals(List.of("upgrade","downgrade","replace","missing"),
                plan.changes().stream().map(Change::reason).toList());
        assertTrue(plan.conflicts().isEmpty());
        assertEquals(3, plan.changes().stream().flatMap(change -> change.previous().stream()).count());
        assertTrue(Catalog.plan(local, remote.subList(3,4), Set.of()).changes().isEmpty());
    }

    @Test void duplicateRemovalRequiresWholeJarReplacement() throws Exception {
        write("one.jar", mod("alpha","1"), Map.of());
        write("two.jar", mod("alpha","2"), Map.of());
        var scan = Catalog.scan(dir);
        assertTrue(Catalog.publish(scan, policy(Set.of("alpha"))).files().isEmpty());
        var plan = Catalog.plan(scan, List.of(scan.files().getFirst().artifact()), Set.of());
        assertEquals("duplicate", plan.changes().getFirst().reason());
        assertEquals(2, plan.changes().getFirst().previous().size());
        assertTrue(plan.conflicts().isEmpty());
        assertFalse(Catalog.plan(scan,List.of(),Set.of()).conflicts().isEmpty());
        var shared = new Artifact(Map.of("alpha","1","keepme","1"), List.of(),1,"shared",false);
        assertFalse(Catalog.plan(local(shared),List.of(scan.files().getFirst().artifact()),Set.of()).conflicts().isEmpty());
    }

    @Test void checksProjectedDependenciesInBothDirectionsAndKeepsWarningsNonBlocking() {
        var extra = artifact("extra","1","e",false, new Dependency("core","[1,2)",false));
        var core = artifact("core","2","c2",false,
                new Dependency("extra","[1]",true), new Dependency("extra","[1,)",true,true),
                new Dependency("absent","[1]",false,true), new Dependency("neoforge","[21.1,)",false));
        var plan = Catalog.plan(local(extra), List.of(core), Set.of(), Map.of("neoforge","20.4.1"));
        assertEquals(3,plan.conflicts().size());
        assertEquals(1,plan.warnings().size());
        assertTrue(plan.conflicts().stream().anyMatch(issue -> issue.contains("neoforge")));
    }

    @Test void projectionCannotRetainLibraryRemovedByUpdate() {
        var old = new Artifact(Map.of("modpack","1"), List.of(),10,"old",false,Map.of("util","1"));
        var next = artifact("modpack","2","new",false, new Dependency("util","*",false));
        var plan = Catalog.plan(local(old),List.of(next), Set.of(), Map.of("util","1"));
        assertEquals(1,plan.conflicts().size());
    }

    @Test void rejectWrongGameAtPublicationAndBeforeClientDownload() throws Exception {
        String other = BuildTarget.MINECRAFT.equals("1.21") ? "1.21.1" : "1.21";
        Path wrong = write("wrong.jar",mod("wronggame","1") + """
                [[dependencies.wronggame]]
                modId="minecraft"
                versionRange="[%s]"
                """.formatted(other),Map.of());
        write("matching.jar",mod("matching","1") + """
                [[dependencies.matching]]
                modId="minecraft"
                versionRange="[%s]"
                """.formatted(BuildTarget.MINECRAFT),Map.of());
        Publication signed = Catalog.publish(Catalog.scan(dir),policy(Set.of("matching","wronggame")));
        assertEquals(1,signed.files().size());
        assertTrue(signed.files().getFirst().artifact().mods().containsKey("matching"));
        assertTrue(signed.classifications().get("wronggame").contains(BuildTarget.MINECRAFT));
        Plan blocked = Catalog.plan(EMPTY,List.of(Catalog.inspect(wrong).artifact()),Set.of());
        assertEquals(1,blocked.conflicts().size());
        assertTrue(blocked.conflicts().getFirst().contains("minecraft"));
        Artifact actualLoader = artifact("loadercheck","1","a",false,
                new Dependency("neoforge","[" + BuildTarget.NEOFORGE + "]",false));
        assertTrue(Catalog.plan(EMPTY,List.of(actualLoader),Set.of()).conflicts().isEmpty());
        assertFalse(Catalog.plan(EMPTY,List.of(actualLoader),Set.of(),Map.of("neoforge","0")).conflicts().isEmpty());
    }

    @Test void nestedServerOnlyEntryPointStopsForcedPublication() throws Exception {
        var entries = Map.of("META-INF/jarjar/metadata.json",
                "{\"jars\":[{\"path\":\"META-INF/jarjar/server.jar\"}]}".getBytes(StandardCharsets.UTF_8),
                "META-INF/jarjar/server.jar", archive(Map.of(TOML,
                        mod("serverlib","1").getBytes(StandardCharsets.UTF_8),
                        "Entrypoint.class", annotation("serverlib","DEDICATED_SERVER"))));
        write("package.jar", mod("world","1"), entries);
        var result = Catalog.publish(Catalog.scan(dir), new Policy(Set.of(), Set.of(),
                Set.of("world"), Set.of(), Set.of(), Set.of()));
        assertTrue(result.files().isEmpty());
        assertEquals("server-only (@Mod)", result.classifications().get("world"));
    }

    @Test void unsafeArchiveEntriesAndHiddenAliasesAreRejectedBeforeReplacement() throws Exception {
        var bad = write("bad.jar", mod("world","1"), Map.of("../outside",new byte[]{1}));
        var alias = write("alias.jar", mod("world","1"), Map.of("META-INF/./neoforge.mods.toml",
                mod("other","2").getBytes(StandardCharsets.UTF_8)));
        assertThrows(IOException.class, () -> Catalog.inspect(bad));
        assertThrows(IOException.class, () -> Catalog.inspect(alias));
        assertEquals(2, Catalog.scan(dir).warnings().size());
    }

    @Test void neverOverwriteModsWithUnrecognizedRuntimeSource() {
        var remote = List.of(artifact("launchermod","2","b",false));
        Plan plan = Catalog.plan(EMPTY, remote, Set.of(), Map.of("launchermod","1"));
        assertEquals(1, plan.conflicts().size());
        assertTrue(plan.conflicts().getFirst().contains("launchermod"));
    }

    @Test void directoryAllocationAndRecursiveNestedArchivesAreBounded() throws Exception {
        byte[] data = archive(Map.of(TOML, mod("primary","1").getBytes(StandardCharsets.UTF_8)));
        byte[] oversized = data.clone();
        java.nio.ByteBuffer.wrap(oversized).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putInt(data.length - 22 + 12, 100_000_000);
        var path = Files.write(dir.resolve("oversize.jar"), oversized);
        IOException problem = assertThrows(IOException.class, () -> Catalog.inspect(path));
        assertTrue(problem.getMessage().contains("directory"));
        for (int i = 1; i <= 5; i++) {
            data = archive(Map.of(TOML, mod("wrapper"+i,"1").getBytes(StandardCharsets.UTF_8),
                    "META-INF/jarjar/metadata.json",
                    "{\"jars\":[{\"path\":\"META-INF/jarjar/sub.jar\"}]}".getBytes(StandardCharsets.UTF_8),
                    "META-INF/jarjar/sub.jar", data));
        }
        Path deep = Files.write(dir.resolve("deep.jar"), data);
        assertThrows(IOException.class, () -> Catalog.inspect(deep));
    }

    private static Policy policy(Set<String> whitelist) {
        return new Policy(whitelist,Set.of(),Set.of(),Set.of(),Set.of(),Set.of());
    }

    private Scan local(Artifact... files) {
        return new Scan(Arrays.stream(files).map(f -> new Local(dir.resolve(f.sha256()+".jar"),f)).toList(),List.of());
    }

    private static Artifact artifact(String id, String version, String hash, boolean optional, Dependency... deps) {
        return new Artifact(Map.of(id,version),List.of(deps),1,hash,optional);
    }

    private static String mod(String id, String version) {
        return "[[mods]]\nmodId=\"" + id + "\"\nversion=\"" + version + "\"\n";
    }

    private Path write(String name, String toml, Map<String, byte[]> more) throws IOException {
        var entries = new LinkedHashMap<>(more);
        entries.put(TOML,toml.getBytes(StandardCharsets.UTF_8));
        return Files.write(dir.resolve(name),archive(entries));
    }

    private static byte[] archive(Map<String,byte[]> entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (JarOutputStream jar = new JarOutputStream(bytes)) {
            for (var entry : entries.entrySet()) {
                jar.putNextEntry(new JarEntry(entry.getKey()));
                jar.write(entry.getValue());
                jar.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] annotation(String id, String dist) {
        var writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "Example", null, "java/lang/Object", null);
        var ann = writer.visitAnnotation("Lnet/neoforged/fml/common/Mod;", true);
        ann.visit("value",id);
        if (dist != null) {
            var sides = ann.visitArray("dist");
            sides.visitEnum(null, "Lnet/neoforged/api/distmarker/Dist;", dist);
            sides.visitEnd();
        }
        ann.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }
}
