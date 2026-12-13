package dev.automodsync.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.automodsync.catalog.Catalog;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Read and changed only on the dedicated control executor. */
final class ServerConfig {
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_]{1,63}");
    private static final int MAX_BYTES = 1_048_576;
    private transient FileService.Stamp source;
    boolean enabled = true;
    String serverName = "Minecraft";
    String bind = "0.0.0.0";
    int port = 25566;
    String externalBaseUrl = "";
    String tlsKeyStore = "";
    String tlsPasswordEnv = "AUTOMODSYNC_TLS_PASSWORD";
    int maxConcurrentDownloads = 16;
    long bytesPerSecond = 0;
    int cacheMiB = 64;
    int scanIntervalSeconds = 60;
    Set<String> whitelist = new LinkedHashSet<>();
    Set<String> blacklist = new LinkedHashSet<>();
    Set<String> forced = new LinkedHashSet<>();
    Set<String> serverOnly = new LinkedHashSet<>();
    Set<String> clientOnly = new LinkedHashSet<>();
    Set<String> optional = new LinkedHashSet<>();

    Catalog.Policy policy() {
        return new Catalog.Policy(whitelist, blacklist, forced, serverOnly, clientOnly, optional);
    }

    static ServerConfig read(Path folder) throws IOException {
        if (Files.isSymbolicLink(folder)) throw new IOException("Unsafe config directory");
        Files.createDirectories(folder);
        Path file = folder.resolve("server.json");
        if (Files.notExists(file, NOFOLLOW_LINKS)) new ServerConfig().save(folder);
        var stamp = FileService.Stamp.read(file);
        if (stamp.size() > MAX_BYTES) throw new IOException("Invalid server.json");
        JsonObject obj = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        JsonObject template = JSON.toJsonTree(new ServerConfig()).getAsJsonObject();
        for (String field : obj.keySet()) {
            if (!template.has(field) || obj.get(field).isJsonNull()) {
                throw new IOException("Unknown or null setting: " + field);
            }
        }
        ServerConfig result = JSON.fromJson(obj, ServerConfig.class);
        result.validate();
        result.source = stamp;
        return result;
    }

    private void validate() throws IOException {
        if (serverName.isBlank() || serverName.length() > 64 || serverName.chars().anyMatch(c ->
            Character.isISOControl(c) || Character.getType(c) == Character.FORMAT || c == '§')
            || bind.isBlank() || port < 1 || port > 65535 || maxConcurrentDownloads < 1 || maxConcurrentDownloads > 128
            || bytesPerSecond < 0 || bytesPerSecond > 100_000_000_000L || cacheMiB < 0 || cacheMiB > 1024
            || (scanIntervalSeconds != 0 && (scanIntervalSeconds < 5 || scanIntervalSeconds > 86400))) {
            throw new IOException("Invalid name, address, port, limits or scan interval in server.json");
        }
        if (!externalBaseUrl.isEmpty()) {
            URI uri = URI.create(externalBaseUrl);
            if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getRawQuery() != null || uri.getFragment() != null || uri.getPort() > 65535 || uri.getPort() == 0
                || !uri.equals(uri.normalize()) || !uri.getRawPath().matches("[a-zA-Z0-9_./-]*")) {
                throw new IOException("externalBaseUrl must be an HTTPS origin or path prefix");
            }
        }
        if (!tlsKeyStore.isEmpty() && (!tlsKeyStore.matches("[A-Za-z0-9_-]+\\.(p12|pfx)")
            || !tlsPasswordEnv.matches("[A-Za-z_][A-Za-z0-9_]*"))) {
            throw new IOException("Invalid TLS keystore filename or password environment variable");
        }
        for (var list : List.of(whitelist, blacklist, forced, serverOnly, clientOnly, optional)) {
            for (String id : list) {
                if (id == null || !ID.matcher(id).matches()) throw new IOException("Invalid mod ID: " + id);
            }
        }
    }

    String fileBase() {
        return externalBaseUrl.isEmpty() ? "" : externalBaseUrl.replaceFirst("/+$", "") + FileService.FILES;
    }

    void save(Path folder) throws IOException {
        validate();
        Path target = folder.resolve("server.json");
        Path temp = Files.createTempFile(folder, ".server-", ".tmp");
        try {
            Files.writeString(temp, JSON.toJson(this) + "\n");
            if (Files.size(temp) > MAX_BYTES) throw new IOException("server.json would exceed 1 MiB");
            // A large bulk scan can outlast a manual edit to the distribution policy.
            if (source != null && !source.equals(FileService.Stamp.read(target))) {
                throw new IOException("server.json changed, retry the command");
            }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            source = FileService.Stamp.read(target);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
