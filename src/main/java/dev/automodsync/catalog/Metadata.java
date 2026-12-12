package dev.automodsync.catalog;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlParser;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import dev.automodsync.Protocol.Dependency;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/** Only declared JarJar paths are inspected. Nested entries never touch the filesystem. */
record Metadata(Map<String, String> mods, List<Dependency> dependencies, Map<String, String> provides) {
    private static final String TOML = "META-INF/neoforge.mods.toml";
    private static final String MANIFEST = "META-INF/MANIFEST.MF";
    private static final String JARJAR = "META-INF/jarjar/metadata.json";
    private static final int DOC_LIMIT = 1024 * 1024;
    private static final int ARCHIVE_LIMIT = 32 * DOC_LIMIT;
    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_]{1,63}");
    private static final Pattern SUBSTITUTION = Pattern.compile("\\$\\{file\\.([a-zA-Z0-9_-]+)}");

    static Metadata read(Path path) throws IOException {
        return read(path, null);
    }

    static Metadata read(Path path, Sides detector) throws IOException {
        Builder builder = new Builder(detector);
        boundDirectory(path);
        try (ZipFile zip = new ZipFile(path.toFile())) {
            if (zip.size() > 250_000) throw new IOException("Excessive archive entries");
            Set<String> seen = new HashSet<>();
            int classBudget = 128 * DOC_LIMIT;
            for (var entries = zip.entries(); entries.hasMoreElements();) {
                var e = entries.nextElement();
                String name = e.getName();
                validateEntry(name, seen);
                if (detector != null && isClass(name)) {
                    if (e.getSize() < 0 || e.getSize() > Math.min(4 * DOC_LIMIT, classBudget)) {
                        throw new IOException("Excessive annotation inspection size");
                    }
                    try (var stream = zip.getInputStream(e)) {
                        byte[] bytes = stream.readNBytes((int) e.getSize() + 1);
                        if (bytes.length != e.getSize()) throw new IOException("Invalid class entry");
                        classBudget -= bytes.length;
                        detector.readClass(bytes);
                    }
                }
            }
            byte[] toml = read(zip, TOML, DOC_LIMIT);
            if (toml == null) throw new IOException("No NeoForge metadata");
            builder.parse(toml, read(zip, MANIFEST, DOC_LIMIT), false);
            for (String nested : paths(read(zip, JARJAR, DOC_LIMIT))) {
                byte[] bytes = read(zip, nested, Math.min(ARCHIVE_LIMIT, builder.remaining));
                if (bytes == null) throw new IOException("Missing declared JarJar entry");
                builder.remaining -= bytes.length;
                builder.nested(bytes, 1);
            }
            if (!Collections.disjoint(builder.mods.keySet(), builder.provides.keySet())) {
                throw new IOException("Embedded mod shadows top-level ID");
            }
            return new Metadata(Collections.unmodifiableMap(builder.mods), List.copyOf(builder.dependencies),
                    Collections.unmodifiableMap(builder.provides));
        } catch (RuntimeException | StackOverflowError badMetadata) {
            throw new IOException("Invalid NeoForge metadata", badMetadata);
        }
    }

    /** ZipFile allocates its central directory before size() is available. Bound that allocation too. */
    private static void boundDirectory(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = channel.size();
            int length = (int) Math.min(size, 65_535 + 22 + 20);
            ByteBuffer tail = readAt(channel, size - length, length);
            for (int i = length - 22; i >= 0; i--) {
                if (tail.getInt(i) != 0x06054b50 || i + 22 + Short.toUnsignedInt(tail.getShort(i + 20)) != length) {
                    continue;
                }
                int entries = Short.toUnsignedInt(tail.getShort(i + 10));
                long bytes = Integer.toUnsignedLong(tail.getInt(i + 12));
                if (i >= 20 && tail.getInt(i - 20) == 0x07064b50) {
                    ByteBuffer zip64 = readAt(channel, tail.getLong(i - 12), 56);
                    if (zip64.getInt(0) != 0x06064b50) throw new IOException("Invalid ZIP64 directory");
                    checkDirectorySize(zip64.getLong(32), zip64.getLong(40));
                    if (bytes == 0xffffffffL) bytes = zip64.getLong(40);
                }
                checkDirectorySize(entries, bytes);
                return;
            }
            throw new IOException("Missing JAR directory");
        }
    }

    private static ByteBuffer readAt(FileChannel channel, long offset, int count) throws IOException {
        if (offset < 0 || offset > channel.size() - count) throw new IOException("Invalid JAR offset");
        ByteBuffer result = ByteBuffer.allocate(count).order(ByteOrder.LITTLE_ENDIAN);
        channel.position(offset);
        while (result.hasRemaining()) if (channel.read(result) < 0) throw new EOFException("Truncated JAR");
        return result.flip();
    }

    private static void checkDirectorySize(long entries, long bytes) throws IOException {
        if (entries < 0 || entries > 250_000 || bytes < 0 || bytes > 32 * DOC_LIMIT) {
            throw new IOException("Excessive JAR directory");
        }
    }

    private static boolean isClass(String name) {
        return name.endsWith(".class") && !name.startsWith("META-INF/versions/");
    }

    private static void validateEntry(String name, Set<String> seen) throws IOException {
        if (name.startsWith("/") || name.contains("\\") || name.contains("//") || name.startsWith("../")
                || name.startsWith("./") || name.contains("/../") || name.contains("/./") ||
                name.endsWith("/..") || name.endsWith("/.") || name.indexOf('\0') != -1) {
            throw new IOException("Unsafe archive entry");
        }
        if ((name.equals(TOML) || name.equals(MANIFEST) || name.equals(JARJAR) ||
                name.startsWith("META-INF/jarjar/")) && !seen.add(name)) {
            throw new IOException("Ambiguous archive metadata");
        }
    }

    private static byte[] read(ZipFile zip, String name, int limit) throws IOException {
        ZipEntry e = zip.getEntry(name);
        if (e == null) return null;
        if (e.isDirectory() || e.getSize() < 0 || e.getSize() > limit) throw new IOException("Oversize JAR metadata");
        try (InputStream in = zip.getInputStream(e)) {
            byte[] bytes = in.readNBytes(limit + 1);
            if (bytes.length != e.getSize()) throw new IOException("Inconsistent JAR entry size");
            return bytes;
        }
    }

    private static Set<String> paths(byte[] metadata) throws IOException {
        if (metadata == null) return Set.of();
        Set<String> paths = new LinkedHashSet<>();
        var object = JsonParser.parseString(new String(metadata, StandardCharsets.UTF_8)).getAsJsonObject();
        for (JsonElement value : object.getAsJsonArray("jars")) {
            String path = value.getAsJsonObject().get("path").getAsString();
            if (!path.startsWith("META-INF/jarjar/") || path.contains("..") || path.contains("\\") ||
                    !path.endsWith(".jar") || path.length() > 512 || paths.size() >= 256) {
                throw new IOException("Invalid JarJar path");
            }
            if (!paths.add(path)) throw new IOException("Duplicate JarJar path");
        }
        return paths;
    }

    private static String id(UnmodifiableConfig table) throws IOException {
        String id = table.get("modId");
        if (id == null || !ID.matcher(id).matches()) throw new IOException("Invalid mod ID");
        return id;
    }

    private static String text(String value, int limit) throws IOException {
        if (value.isBlank() || value.length() > limit || value.chars().anyMatch(c ->
                Character.isISOControl(c) || Character.getType(c) == Character.FORMAT || c == '§')
                || value.contains("${")) throw new IOException("Invalid or unresolved version");
        return value;
    }

    private static String substitute(String value, Map<String, String> values) throws IOException {
        if (value.length() > 1024) throw new IOException("Excessive version expression");
        var matcher = SUBSTITUTION.matcher(value);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String replacement = values.get(matcher.group(1));
            if (replacement == null || replacement.length() > 256) throw new IOException("Invalid version substitution");
            matcher.appendReplacement(result, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        return matcher.appendTail(result).toString();
    }

    private static final class Builder {
        private final Map<String, String> mods = new LinkedHashMap<>();
        private final Map<String, String> provides = new LinkedHashMap<>();
        private final Set<Dependency> dependencies = new LinkedHashSet<>();
        private final Sides detector;
        private int remaining = 128 * DOC_LIMIT;
        private int archiveCount;
        private int nestedEntries;

        private Builder(Sides detector) {
            this.detector = detector;
        }

        private void parse(byte[] toml, byte[] manifest, boolean nested) throws IOException {
            var root = new TomlParser().parse(new StringReader(new String(toml, StandardCharsets.UTF_8)));
            List<UnmodifiableConfig> entries = root.get("mods");
            if (entries == null || entries.isEmpty()) throw new IOException("Missing mod declarations");
            Map<String, String> values = new HashMap<>();
            UnmodifiableConfig properties = root.get("properties");
            if (properties != null) {
                for (var entry : properties.entrySet()) {
                    Object property = entry.getValue();
                    values.put(entry.getKey(), String.valueOf(property));
                }
            }
            String jarVersion = manifest == null ? null :
                    new Manifest(new ByteArrayInputStream(manifest)).getMainAttributes().getValue("Implementation-Version");
            values.put("jarVersion", Objects.requireNonNullElse(jarVersion, "0.0NONE"));
            for (UnmodifiableConfig mod : entries) {
                String id = id(mod);
                String version = text(substitute(mod.getOrElse("version", "1"), values), 128);
                if (nested) {
                    provides.merge(id, version, (a,b) -> Catalog.compare(a,b) >= 0 ? a : b);
                } else if (mods.putIfAbsent(id, version) != null) {
                    throw new IOException("Duplicate mod ID in JAR");
                }
                if (mods.size() > 128 || provides.size() > 256) throw new IOException("Too many IDs");
                List<UnmodifiableConfig> deps = root.getOrElse("dependencies." + id, List.of());
                for (UnmodifiableConfig item : deps) {
                    String side = item.getOrElse("side", "BOTH");
                    if ("SERVER".equalsIgnoreCase(side)) continue;
                    String range = substitute(item.getOrElse("versionRange", "*"), values).strip();
                    range = range.isBlank() ? "*" : text(range, 256);
                    String type = item.getOrElse("type", "required");
                    String target = id(item);
                    Dependency dep = switch (type.toLowerCase(Locale.ROOT)) {
                        case "required" -> new Dependency(target, range, false, false);
                        case "optional" -> new Dependency(target, range, false, true);
                        case "incompatible" -> new Dependency(target, range, true, false);
                        case "discouraged" -> new Dependency(target, range, true, true);
                        default -> throw new IOException("Unknown dependency type");
                    };
                    dependencies.add(dep);
                    if (dependencies.size() > 512) throw new IOException("Too many dependencies");
                }
            }
        }

        /** Bound total inflated bytes, including skipped nested entries, to avoid ZIP bombs. */
        private void nested(byte[] bytes, int depth) throws IOException {
            if (depth > 4 || ++archiveCount > 256) throw new IOException("Excessive JarJar nesting");
            Map<String, byte[]> docs = new HashMap<>();
            Set<String> seen = new HashSet<>();
            int initialCount = nestedEntries;
            try (var in = new ZipInputStream(new ByteArrayInputStream(bytes))) {
                byte[] buffer = new byte[8192];
                for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                    if (++nestedEntries > 100_000) throw new IOException("Excessive JarJar entries");
                    String name = e.getName();
                    validateEntry(name, seen);
                    boolean archive = name.startsWith("META-INF/jarjar/") && name.endsWith(".jar");
                    boolean annotation = detector != null && isClass(name);
                    boolean keep = annotation || archive || name.equals(TOML) || name.equals(MANIFEST) || name.equals(JARJAR);
                    ByteArrayOutputStream out = keep ? new ByteArrayOutputStream() : null;
                    int limit = archive ? ARCHIVE_LIMIT : annotation ? 4 * DOC_LIMIT : DOC_LIMIT;
                    for (int n; (n = in.read(buffer)) != -1; ) {
                        remaining -= n;
                        if (remaining < 0 || (keep && out.size() + n > limit)) {
                            throw new IOException("JarJar metadata exceeds inspection budget");
                        }
                        if (keep) out.write(buffer, 0, n);
                    }
                    if (annotation) detector.readClass(out.toByteArray());
                    else if (keep) docs.put(name, out.toByteArray());
                }
            }
            if (initialCount == nestedEntries) throw new IOException("Empty or malformed JarJar archive");
            if (docs.containsKey(TOML)) parse(docs.get(TOML), docs.get(MANIFEST), true);
            for (String child : paths(docs.get(JARJAR))) {
                byte[] nested = docs.get(child);
                if (nested == null) throw new IOException("Missing nested JarJar entry");
                nested(nested, depth + 1);
            }
        }
    }
}
