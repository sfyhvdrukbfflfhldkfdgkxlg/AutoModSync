package dev.automodsync.catalog;

import dev.automodsync.BuildTarget;
import dev.automodsync.Protocol.Artifact;
import dev.automodsync.Protocol.Dependency;
import org.apache.maven.artifact.versioning.DefaultArtifactVersion;
import org.apache.maven.artifact.versioning.InvalidVersionSpecificationException;
import org.apache.maven.artifact.versioning.VersionRange;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Disk catalog, opt-in publication policy, and a side-effect-free installation planner. */
public final class Catalog {
    private Catalog() {}

    public record Local(Path path, Artifact artifact) {}
    public record Scan(List<Local> files, List<String> warnings) {
        public Scan {
            files = List.copyOf(files);
            warnings = List.copyOf(warnings);
        }
    }
    public record Policy(Set<String> whitelist, Set<String> blacklist, Set<String> forced,
                         Set<String> serverOnly, Set<String> clientOnly, Set<String> optional) {
        private boolean authorized(String id) {
            return whitelist.contains(id) || forced.contains(id) || optional.contains(id);
        }
    }
    public record Publication(List<Local> files, List<String> warnings, Map<String, String> classifications) {}
    public record BulkWhitelist(Set<String> added, Publication publication) {}
    public record Change(Artifact target, List<Local> previous, String reason) {}
    public record Plan(List<Change> changes, List<String> conflicts, List<String> warnings) {}

    private static final Set<String> PROTECTED = Set.of("minecraft", "neoforge", "automodsync",
            "forge", "fml", "javafml", "lowcodefml", "java", "modlauncher");

    public static boolean reserved(String id) {
        return PROTECTED.contains(id);
    }

    /** Flat, deterministic scan. Unrecognized archives are never deleted or served. */
    public static Scan scan(Path modsDir) throws IOException {
        Path root = modsDir.toAbsolutePath().normalize();
        if (Files.notExists(root, NOFOLLOW_LINKS)) return new Scan(List.of(), List.of());
        if (!Files.isDirectory(root, NOFOLLOW_LINKS) || Files.isSymbolicLink(root)) {
            throw new IOException("Unsafe mods directory");
        }
        List<Local> files = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        try (var entries = Files.list(root)) {
            for (Path path : entries.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)
                    .endsWith(".jar")).sorted().toList()) {
                if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                try {
                    files.add(inspect(path));
                } catch (IOException e) {
                    if (e instanceof java.io.InterruptedIOException) throw e;
                    warnings.add(path.getFileName() + " (" + e.getMessage() + ")");
                }
            }
        }
        return new Scan(files, warnings);
    }

    /** Accepts a content-addressed .part file as well as installed JARs. Never loads mod classes. */
    public static Local inspect(Path jar) throws IOException {
        Path path = jar.toAbsolutePath().normalize();
        BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.isOther() || before.isSymbolicLink() ||
                before.size() <= 0 || before.size() > (4L << 30)) {
            throw new IOException("Unsupported file type or size");
        }
        Metadata metadata = Metadata.read(path);
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        try (InputStream stream = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[131072];
            int n;
            while ((n = stream.read(buffer)) != -1) {
                if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                sha.update(buffer, 0, n);
            }
        }
        BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!after.isRegularFile() || !Objects.equals(before.fileKey(), after.fileKey())
                || before.size() != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime())) {
            throw new IOException("JAR changed during inspection");
        }
        return new Local(path, new Artifact(metadata.mods(), metadata.dependencies(), before.size(),
                HexFormat.of().formatHex(sha.digest()), false, metadata.provides()));
    }

    private static Map<String, List<Local>> index(List<Local> files) {
        Map<String, List<Local>> byId = new LinkedHashMap<>();
        for (Local file : files) {
            for (String id : file.artifact.mods().keySet()) {
                byId.computeIfAbsent(id, k -> new ArrayList<>()).add(file);
            }
        }
        return byId;
    }

    /** No inference, including dependency closure, can confer distribution rights. */
    public static Publication publish(Scan scan, Policy policy) {
        return resolve(scan, policy, false).publication();
    }

    /** Explicit admin action. Expand only the current scan to concrete IDs, never to a persistent wildcard. */
    public static BulkWhitelist bulkWhitelist(Scan scan, Policy policy) {
        return resolve(scan, policy, true);
    }

    private static BulkWhitelist resolve(Scan scan, Policy policy, boolean bulk) {
        var byId = index(scan.files);
        Set<String> added = new LinkedHashSet<>();
        Map<String, String> classifications = new LinkedHashMap<>();
        List<Artifact> approved = new ArrayList<>();
        Map<String, Local> source = new HashMap<>();
        for (Local local : scan.files) {
            Artifact file = local.artifact;
            Set<String> ids = file.mods().keySet();
            String reason = denyReason(file, policy, byId);
            if (reason != null) {
                ids.forEach(id -> classifications.put(id, reason));
                continue;
            }
            var inspection = Sides.inspect(local.path, file);
            Sides.Side side = inspection.side();
            if (side == Sides.Side.SERVER || side == Sides.Side.UNREADABLE) {
                ids.forEach(id -> classifications.put(id, side == Sides.Side.SERVER ?
                        "server-only (@Mod)" : "unreadable annotations"));
                continue;
            }
            if (!ids.stream().allMatch(policy::authorized)) {
                // A single unconfirmed mod in a shared archive blocks the entire bulk grant.
                boolean confirmed = bulk && Stream.concat(ids.stream(), file.provides().keySet().stream())
                        .allMatch(id -> inspection.clientIds().contains(id) || policy.clientOnly.contains(id)
                                || policy.authorized(id));
                if (!confirmed) {
                    String label = side == Sides.Side.CLIENT || !Collections.disjoint(ids, policy.clientOnly)
                            ? "client-only (unpublished)" : side == Sides.Side.BOTH
                            ? "both sides (admin review required)" : "admin review required";
                    ids.forEach(id -> classifications.put(id, label));
                    continue;
                }
                for (String id : ids) if (!policy.authorized(id)) added.add(id);
            }
            boolean forced = !Collections.disjoint(ids, policy.forced);
            boolean optional = !forced && (side == Sides.Side.CLIENT ||
                    ids.stream().allMatch(id -> policy.clientOnly.contains(id) || policy.optional.contains(id)));
            String category = forced ? "forced" : optional ? "optional" : "required";
            ids.forEach(id -> classifications.put(id, category));
            Artifact entry = markOptional(file, optional);
            approved.add(entry);
            source.put(file.sha256(), local);
        }

        Set<String> required = closure(approved, Set.of());
        Map<String, String> versions = versionsOf(approved);
        Set<String> warnings = new LinkedHashSet<>();
        List<Local> published = new ArrayList<>();
        for (Artifact file : approved) {
            Local original = source.get(file.sha256());
            boolean promote = file.optional() && required.contains(file.sha256());
            if (promote) file.mods().keySet().forEach(id -> classifications.put(id, "required dependency"));
            published.add(new Local(original.path, promote ? markOptional(file, false) : file));
            for (Dependency dep : file.dependencies()) {
                if (reserved(dep.id()) || dep.optional() || dep.incompatible()) continue;
                String available = versions.get(dep.id());
                if (available == null || !matches(available, dep.range())) {
                    String detail = available == null ? "unpublished" : "version mismatch";
                    warnings.add(firstId(file) + " requires " + dep.id() + " (" + detail + ")");
                }
            }
        }
        var result = new Publication(List.copyOf(published), List.copyOf(warnings),
                Collections.unmodifiableMap(classifications));
        return new BulkWhitelist(Collections.unmodifiableSet(added), result);
    }

    private static String denyReason(Artifact file, Policy policy, Map<String, List<Local>> byId) {
        Set<String> all = new HashSet<>(file.mods().keySet());
        all.addAll(file.provides().keySet());
        if (!Collections.disjoint(all, PROTECTED)) return "protected";
        if (!Collections.disjoint(all, policy.blacklist)) return "blacklisted";
        if (!Collections.disjoint(all, policy.serverOnly)) return "server-only";
        if (file.mods().keySet().stream().anyMatch(id -> byId.get(id).size() != 1)) return "duplicate";
        for (Dependency dep : file.dependencies()) {
            if (dep.id().equals("minecraft") && !(dep.incompatible() && dep.optional()) &&
                    matches(BuildTarget.MINECRAFT, dep.range()) == dep.incompatible()) {
                return "incompatible with Minecraft " + BuildTarget.MINECRAFT;
            }
        }
        return null;
    }

    private static Artifact markOptional(Artifact file, boolean flag) {
        return new Artifact(file.mods(), file.dependencies(), file.size(), file.sha256(), flag, file.provides());
    }

    public static Plan plan(Scan scan, List<Artifact> remote, Set<String> selectedOptionalHashes) {
        return plan(scan, remote, selectedOptionalHashes, Map.of());
    }

    /** runtimeVersions accounts for NeoForge, Minecraft and mods supplied by other loaders. */
    public static Plan plan(Scan scan, List<Artifact> remote, Set<String> selectedOptionalHashes,
                            Map<String, String> runtimeVersions) {
        Set<String> conflicts = new LinkedHashSet<>();
        Set<String> warnings = new LinkedHashSet<>(scan.warnings);
        List<Change> changes = new ArrayList<>();
        var localIndex = index(scan.files);
        Set<String> selected = closure(remote, selectedOptionalHashes);
        Set<String> claimed = new HashSet<>();
        Set<Path> displaced = new HashSet<>();
        List<Artifact> finalFiles = new ArrayList<>();
        for (Artifact target : remote) {
            if (!selected.contains(target.sha256())) continue;
            if (!Collections.disjoint(target.mods().keySet(), PROTECTED) ||
                    !Collections.disjoint(target.provides().keySet(), PROTECTED)) {
                conflicts.add(firstId(target) + " contains protected IDs");
                continue;
            }
            Map<Path, Local> previous = new LinkedHashMap<>();
            boolean duplicate = false;
            for (String id : target.mods().keySet()) {
                if (!claimed.add(id)) conflicts.add("Duplicate remote ID " + id);
                List<Local> existing = localIndex.getOrDefault(id, List.of());
                if (existing.isEmpty() && runtimeVersions.containsKey(id)) {
                    conflicts.add("Already loaded outside a replaceable top-level JAR: " + id);
                }
                if (existing.size() > 1) duplicate = true;
                for (Local file : existing) previous.put(file.path, file);
            }
            finalFiles.add(target);
            for (Local file : previous.values()) {
                if (!target.mods().keySet().containsAll(file.artifact.mods().keySet()) ||
                        !Collections.disjoint(file.artifact.provides().keySet(), PROTECTED) ||
                        !displaced.add(file.path)) {
                    conflicts.add("Cannot safely replace shared JAR " + file.path.getFileName());
                }
            }
            List<Local> old = List.copyOf(previous.values());
            if (old.size() == 1 && old.getFirst().artifact.sha256().equals(target.sha256())) continue;
            changes.add(new Change(target, old, duplicate ? "duplicate" : reason(old, target)));
        }
        Map<String, String> projected = new HashMap<>(runtimeVersions);
        Set<String> retained = new HashSet<>();
        for (Local local : scan.files) {
            // A removed JAR can take embedded dependencies with it.
            local.artifact.mods().keySet().forEach(projected::remove);
            local.artifact.provides().keySet().forEach(projected::remove);
            if (displaced.contains(local.path)) continue;
            for (String id : local.artifact.mods().keySet()) {
                if (!retained.add(id)) conflicts.add("Duplicate installed ID " + id);
            }
            finalFiles.add(local.artifact);
        }
        projected.putAll(versionsOf(finalFiles));
        // Prefer the real loader version. The build target also covers scans without a running loader.
        projected.put("minecraft",runtimeVersions.getOrDefault("minecraft",BuildTarget.MINECRAFT));
        projected.put("neoforge",runtimeVersions.getOrDefault("neoforge",BuildTarget.NEOFORGE));
        for (Artifact file : finalFiles) {
            for (Dependency dep : file.dependencies()) {
                String version = projected.get(dep.id());
                if (version == null && (dep.optional() || dep.incompatible() || reserved(dep.id()))) continue;
                boolean match = version != null && matches(version, dep.range());
                if (match == dep.incompatible()) {
                    String issue = firstId(file) + (dep.incompatible() ? " conflicts with " : " requires ")
                            + dep.id() + " " + dep.range() + " (" + (version == null ? "missing" : version) + ")";
                    if (dep.optional() && dep.incompatible()) warnings.add(issue);
                    else conflicts.add(issue);
                }
            }
        }
        return new Plan(List.copyOf(changes), List.copyOf(conflicts), List.copyOf(warnings));
    }

    private static String reason(List<Local> previous, Artifact target) {
        if (previous.isEmpty()) return "missing";
        for (Local old : previous) {
            for (var entry : target.mods().entrySet()) {
                String was = old.artifact.mods().get(entry.getKey());
                if (was == null) continue;
                int cmp = compare(entry.getValue(), was);
                if (cmp > 0) return "upgrade";
                if (cmp < 0) return "downgrade";
            }
        }
        return "replace";
    }

    private static String firstId(Artifact file) {
        return file.mods().keySet().iterator().next();
    }

    /** Iterative traversal handles cyclic dependencies and large packs without recursion. */
    private static Set<String> closure(List<Artifact> remote, Set<String> choices) {
        Map<String, Artifact> direct = new HashMap<>();
        Deque<Artifact> todo = new ArrayDeque<>();
        Set<String> selected = new HashSet<>();
        for (Artifact file : remote) {
            file.mods().keySet().forEach(id -> direct.put(id, file));
            if ((!file.optional() || choices.contains(file.sha256())) && selected.add(file.sha256())) todo.add(file);
        }
        while (!todo.isEmpty()) {
            Artifact file = todo.removeFirst();
            for (Dependency dep : file.dependencies()) {
                if (dep.incompatible() || dep.optional() || reserved(dep.id())) continue;
                // A bundled library does not authorize selecting an unrelated optional parent.
                Artifact explicit = direct.get(dep.id());
                if (explicit != null && selected.add(explicit.sha256())) todo.addLast(explicit);
            }
        }
        return selected;
    }

    private static Map<String, String> versionsOf(List<Artifact> files) {
        Map<String, String> versions = new HashMap<>();
        for (Artifact file : files) {
            file.provides().forEach((id, v) -> versions.merge(id, v, (a,b) -> compare(a,b) >= 0 ? a : b));
        }
        for (Artifact file : files) versions.putAll(file.mods());
        return versions;
    }

    static int compare(String a, String b) {
        return new DefaultArtifactVersion(a).compareTo(new DefaultArtifactVersion(b));
    }

    static boolean matches(String version, String range) {
        if (range == null || range.isBlank() || range.equals("*")) return true;
        try {
            return VersionRange.createFromVersionSpec(range).containsVersion(new DefaultArtifactVersion(version));
        } catch (InvalidVersionSpecificationException | IllegalArgumentException ex) {
            return false;
        }
    }
}
