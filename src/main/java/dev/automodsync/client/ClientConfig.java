package dev.automodsync.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.automodsync.Protocol;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.*;
import java.util.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** All disk operations in this class are invoked on worker threads. */
public final class ClientConfig {
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    public boolean enabled = true;
    public boolean autoUpdate = true;
    public boolean autoReconnect = true;
    public boolean allowDeferred = true;
    public boolean archiveBackups = false;
    public boolean rollbackOnNextLaunch = false;
    public boolean requireHttps = false;
    public boolean showOptionalOnJoin = false;
    public int port = 25566;
    public int parallelism = 4;
    public long bytesPerSecond = 0;
    public int retries = 3;
    public long maxDownloadBytes = 16L << 30;
    public int probeTimeoutMillis = 3500;
    public Map<String,String> endpoints = new TreeMap<>();
    public Map<String,String> trustedServers = new TreeMap<>();
    public Map<String,Set<String>> selectedOptionalIds = new TreeMap<>();

    public record Rejoin(String address, String name, String fingerprint, long createdAt) {}

    static Path dir(Path game) throws IOException {
        Path path = game.toAbsolutePath().normalize();
        for (String child : List.of("config","automodsync")) {
            path = path.resolve(child);
            if (Files.notExists(path, NOFOLLOW_LINKS)) {
                try { Files.createDirectory(path); } catch (FileAlreadyExistsException concurrent) { /* inspect below */ }
            }
            if (!Files.isDirectory(path, NOFOLLOW_LINKS) || Files.isSymbolicLink(path))
                throw new IOException("Unsafe configuration directory");
        }
        return path;
    }

    private static <T> T read(Path path, Class<T> type) throws IOException {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path)>2_097_152) throw new IOException("Invalid "+path.getFileName());
        try (var in=Files.newInputStream(path,NOFOLLOW_LINKS)) {
            T value = JSON.fromJson(new String(in.readNBytes(2_097_153),java.nio.charset.StandardCharsets.UTF_8),type);
            if (value==null) throw new IOException("Empty "+path.getFileName());
            return value;
        } catch (RuntimeException e) { throw new IOException("Invalid JSON in "+path.getFileName(),e); }
    }

    private static void write(Path path, Object obj) throws IOException {
        if (Files.exists(path,NOFOLLOW_LINKS) && !Files.isRegularFile(path,NOFOLLOW_LINKS))
            throw new IOException("Unsafe "+path.getFileName());
        Path tmp = Files.createTempFile(path.getParent(),"ams-",".tmp");
        try {
            Files.writeString(tmp,JSON.toJson(obj)+"\n",StandardOpenOption.TRUNCATE_EXISTING,NOFOLLOW_LINKS);
            try { Files.move(tmp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(tmp,path,StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(tmp); }
    }

    public static synchronized ClientConfig load(Path game) throws IOException {
        Path path=dir(game).resolve("client.json");
        if (Files.notExists(path,NOFOLLOW_LINKS)) write(path,new ClientConfig());
        ClientConfig c=read(path,ClientConfig.class);
        if (c.parallelism<1 || c.parallelism>16 || c.retries<0 || c.retries>10 || c.bytesPerSecond<0
                || c.maxDownloadBytes<1 || c.probeTimeoutMillis<500 || c.probeTimeoutMillis>60000
                || c.port<1 || c.port>65535 || c.endpoints==null || c.trustedServers==null || c.selectedOptionalIds==null)
            throw new IOException("Invalid client.json settings");
        for (String pin : c.trustedServers.values())
            if (pin==null || !pin.matches("(?i)[a-f0-9]{64}")) throw new IOException("Invalid public key fingerprint");
        for (String endpoint : c.endpoints.values()) Protocol.endpoint(endpoint);
        for (Set<String> ids : c.selectedOptionalIds.values())
            if (ids==null || ids.contains(null)) throw new IOException("Invalid optional IDs");
        return c;
    }
    synchronized void save(Path game) throws IOException { write(dir(game).resolve("client.json"),this); }

    static synchronized void authorize(Path game, String key, String fingerprint, Set<String> optional) throws IOException {
        ClientConfig current = load(game);
        String old=current.trustedServers.get(key);
        if (!current.enabled || (old!=null && !old.equalsIgnoreCase(fingerprint)))
            throw new IOException("Trust settings changed during review");
        current.trustedServers.put(key,fingerprint);
        current.selectedOptionalIds.put(key,new TreeSet<>(optional));
        current.save(game);
    }

    static void schedule(Path game, Rejoin target) throws IOException {
        write(dir(game).resolve("rejoin.json"),target);
    }
    static Rejoin consume(Path game) throws IOException {
        Path path=dir(game).resolve("rejoin.json");
        if (Files.notExists(path,NOFOLLOW_LINKS)) return null;
        Rejoin r=read(path,Rejoin.class);
        Files.delete(path);
        long age=System.currentTimeMillis()-r.createdAt();
        return age>=0 && age<86_400_000 && r.address()!=null && r.name()!=null && r.fingerprint()!=null ? r : null;
    }

    static String key(String host, int mcPort) {
        String s=host.toLowerCase(Locale.ROOT);
        if (s.contains(":") && !s.startsWith("[")) s="["+s+"]";
        return s+":"+mcPort;
    }
    URI manifestUrl(String host, int mcPort) throws IOException {
        try {
            String override=endpoints.get(key(host,mcPort));
            URI uri=override==null ? new URI(requireHttps ? "https" : "http",null,host,port,Protocol.PREFIX+"manifest",null,null)
                    : Protocol.endpoint(override);
            if (requireHttps && !"https".equalsIgnoreCase(uri.getScheme())) throw new IOException("HTTPS is required");
            return uri;
        } catch (URISyntaxException e) { throw new IOException("Invalid server host",e); }
    }
}
