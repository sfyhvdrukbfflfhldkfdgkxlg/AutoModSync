package dev.automodsync.server;

import dev.automodsync.Protocol;
import dev.automodsync.catalog.Catalog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * All mutations including publishing and shutdown happen in serial order on the control thread.
 * HTTP readers use a single immutable index. Suggestions only read a volatile list.
 */
final class SyncServer implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger("AutoModSync");
    private final Path folder, mods;
    private volatile List<String> ids = List.of();
    private volatile int pages = 1;
    private ServerConfig config;
    private KeyPair key;
    private FileService service;
    private Catalog.Publication published;
    private Map<String, Catalog.Local> byId = Map.of();
    private Map<Path, FileService.Stamp> stamps;
    private FileService.Index index;
    private long nextScan, nextSign;
    private String failure;

    SyncServer(Path folder, Path mods) {
        this.folder = folder.toAbsolutePath().normalize();
        this.mods = mods.toAbsolutePath().normalize();
    }

    List<String> ids() { return ids; }
    int pages() { return pages; }

    @Override public void close() {
        if (service != null) service.close();
        service = null;
        index = null;
        pages = 1;
        key = null;
    }

    List<String> reload() throws Exception { return reload(false); }

    List<String> whitelistAll() throws Exception { return reload(true); }

    private List<String> reload(boolean bulk) throws Exception {
        close();
        config = null;
        try {
            config = ServerConfig.read(folder);
            if (config.enabled) {
                key = Identity.load(folder);
                service = new FileService(config, Identity.tls(folder, config,
                    config.tlsKeyStore.isEmpty() ? null : System.getenv(config.tlsPasswordEnv)));
            }
            return scan(bulk);
        } catch (Exception trouble) {
            close();
            failure = trouble.toString();
            throw trouble;
        }
    }

    void add(String list, String id) throws Exception {
        // Re-read first to preserve edits made by the administrator since the last reload.
        var updated = ServerConfig.read(folder);
        switch (list) {
            case "blacklist" -> updated.blacklist.add(id);
            case "whitelist" -> {
                if (updated.blacklist.contains(id) || updated.serverOnly.contains(id)) {
                    throw new IOException("Explicitly blocked in server.json: " + id);
                }
                updated.whitelist.add(id);
            }
            default -> throw new IllegalArgumentException("Unknown list");
        }
        updated.save(folder);
        reload();
    }

    private Map<Path, FileService.Stamp> observe() throws IOException {
        var result = new HashMap<Path, FileService.Stamp>();
        if (Files.isSymbolicLink(mods)) throw new IOException("mods directory must not be a symlink");
        try (var stream = Files.newDirectoryStream(mods)) {
            for (Path p : stream) {
                if (p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")
                    && Files.isRegularFile(p, NOFOLLOW_LINKS)) result.put(p, FileService.Stamp.read(p));
            }
        }
        return Map.copyOf(result);
    }

    private byte[] sign(Catalog.Publication result) throws IOException {
        var manifest = new Protocol.Manifest(Protocol.VERSION, config.serverName, System.currentTimeMillis(),
            config.fileBase(), result.files().stream().map(Catalog.Local::artifact).toList(),
            result.warnings().stream().filter(s -> s.length() <= 256).limit(128).toList());
        byte[] data = Protocol.GSON.toJson(Protocol.sign(manifest, key)).getBytes(StandardCharsets.UTF_8);
        nextSign = System.nanoTime() + TimeUnit.HOURS.toNanos(1);
        return data;
    }

    List<String> scan() throws Exception { return scan(false); }

    private List<String> scan(boolean bulk) throws Exception {
        if (config == null || (config.enabled && service == null)) {
            throw new IOException("Use /automodsync reload to restart the service");
        }
        try {
            Map<Path, FileService.Stamp> before = observe();
            var local = Catalog.scan(mods);
            var batch = bulk ? Catalog.bulkWhitelist(local, config.policy()) : null;
            var result = bulk ? batch.publication() : Catalog.publish(local, config.policy());
            var files = new TreeMap<String, Catalog.Local>();
            for (var mod : local.files()) for (String id : mod.artifact().mods().keySet()) files.put(id, mod);
            FileService.Index ready = null;
            if (service != null) {
                ready = FileService.Index.build(mods, result.files(), sign(result), (long) config.cacheMiB << 20);
            }
            if (!before.equals(observe())) throw new IOException("mods changed while scanning");
            // Save once, after validating the entire prospective index and before making it visible.
            if (bulk && !batch.added().isEmpty()) {
                config.whitelist.addAll(batch.added());
                config.save(folder);
            }
            byId = files;
            ids = List.copyOf(files.keySet());
            stamps = before;
            published = result;
            index = ready;
            pages = index == null ? 1 : Math.max(1, Math.ceilDiv(published.files().size(), 10));
            if (service != null) service.publish(ready);
            failure = null;
            for (String problem : local.warnings()) LOG.log(System.Logger.Level.WARNING, "Catalog: " + problem);
            for (String problem : result.warnings()) LOG.log(System.Logger.Level.WARNING, "Distribution: " + problem);
            LOG.log(System.Logger.Level.INFO, status());
            if (!bulk) return List.of(status());
            int skipped = local.files().size() + local.warnings().size() - result.files().size();
            return List.of("AutoModSync whitelist | added=" + batch.added().size() + " skipped=" + skipped
                    + " (IDs added, JARs skipped) | /automodsync info <modid>", status());
        } catch (Exception trouble) {
            revoke(trouble);
            throw trouble;
        } finally {
            scheduleScan();
        }
    }

    private void revoke(Exception trouble) {
        if (service != null) service.publish(null);
        index = null;
        pages = 1;
        failure = trouble.toString();
    }

    private void scheduleScan() {
        nextScan = System.nanoTime() + TimeUnit.SECONDS.toNanos(config.scanIntervalSeconds);
    }

    void poll(long nowNanos) throws Exception {
        if (service == null) return;
        try {
            if (config.scanIntervalSeconds > 0 && nowNanos - nextScan >= 0) {
                scheduleScan();
                if (index == null || !stamps.equals(observe())) {
                    scan();
                    return;
                }
            }
            if (index != null && nowNanos - nextSign >= 0) {
                index = new FileService.Index(sign(published), index.blobs(), index.cachedBytes());
                service.publish(index);
            }
        } catch (Exception trouble) {
            revoke(trouble);
            throw trouble;
        }
    }

    String status() {
        if (failure != null) return "AutoModSync unavailable: " + failure;
        if (index == null) return "AutoModSync disabled";
        return "AutoModSync " + (config.tlsKeyStore.isEmpty() ? "HTTP" : "HTTPS")
            + " port=" + service.port() + " files=" + index.blobs().size() + " cached=" + index.cachedBytes()
            + " B, warnings=" + published.warnings().size() + ", Ed25519 SHA-256=" + Protocol.fingerprint(key.getPublic());
    }

    String info(String id) {
        var local = byId.get(id);
        if (local == null || published == null) return id + " | no local metadata";
        var a = local.artifact();
        return id + " " + a.mods().get(id) + " | " + published.classifications().getOrDefault(id, "unclassified")
            + " | " + local.path().getFileName() + " | " + a.size() + " B | SHA-256=" + a.sha256()
            + " | dependencies=" + a.dependencies() + " | bundled=" + a.provides();
    }

    List<String> list(int page) {
        if (published == null || index == null) return List.of(status());
        List<String> result = new ArrayList<>();
        int count = published.files().size();
        if (page < 1 || page > pages) return List.of("Page must be in 1.." + pages);
        result.add("AutoModSync | " + count + " files | " + page + "/" + pages);
        published.files().stream().skip((long) (page - 1) * 10).limit(10).forEach(entry -> {
            var a = entry.artifact();
            result.add((a.optional() ? "[optional] " : "[required] ") + a.mods() + " (" + a.size() + " B)");
        });
        return result;
    }
}
