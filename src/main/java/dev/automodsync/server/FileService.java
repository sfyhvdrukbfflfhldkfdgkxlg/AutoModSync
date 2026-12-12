package dev.automodsync.server;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import dev.automodsync.catalog.Catalog;

import javax.net.ssl.SSLContext;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Only the immutable digest index can select a resource. No request data goes into a filesystem path. */
final class FileService implements AutoCloseable {
    static final String MANIFEST = "/automodsync/v1/manifest";
    static final String FILES = "/automodsync/v1/files/";
    private static final Pattern HASH = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern RANGE = Pattern.compile("bytes=(\\d*)-(\\d*)");

    record Stamp(long size, FileTime modified, Object key) {
        static Stamp read(Path path) throws IOException {
            BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (!a.isRegularFile() || Files.isSymbolicLink(path)) throw new IOException("Not a regular file");
            return new Stamp(a.size(), a.lastModifiedTime(), a.fileKey());
        }
    }

    record Blob(Path path, Stamp stamp, byte[] bytes) {
        InputStream open(long offset) throws IOException {
            if (Files.isSymbolicLink(path.getParent()) || !path.toRealPath().equals(path) || !stamp.equals(Stamp.read(path))) {
                throw new IOException("File changed during publication");
            }
            if (bytes != null) return new ByteArrayInputStream(bytes, (int) offset, bytes.length - (int) offset);
            FileChannel ch = FileChannel.open(path, StandardOpenOption.READ, NOFOLLOW_LINKS);
            try {
                if (ch.size() != stamp.size() || !stamp.equals(Stamp.read(path))) throw new IOException("Stale file");
                return Channels.newInputStream(ch.position(offset));
            } catch (IOException | RuntimeException e) {
                ch.close();
                throw e;
            }
        }
    }

    record Index(byte[] manifest, Map<String, Blob> blobs, long cachedBytes) {
        static Index build(Path mods, List<Catalog.Local> approved, byte[] manifest, long budget)
                throws IOException, NoSuchAlgorithmException {
            Map<String, Blob> blobs = new HashMap<>();
            long cached = 0;
            Path root = mods.toRealPath();
            if (Files.isSymbolicLink(mods)) throw new IOException("Unsafe mods path");
            for (var local : approved) {
                var file = local.artifact();
                Path path = local.path().toAbsolutePath().normalize();
                if (!root.equals(path.getParent().toRealPath()) || !path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")
                    || Files.isSymbolicLink(path) || !HASH.matcher(file.sha256()).matches()) {
                    throw new IOException("Unsafe mod path or invalid digest");
                }
                path = root.resolve(path.getFileName());
                Stamp stamp = Stamp.read(path);
                if (stamp.size() != file.size() || stamp.size() < 1) throw new IOException("File changed during scan");
                byte[] bytes = null;
                if (stamp.size() <= Math.min(budget - cached, 8L << 20)) {
                    try (InputStream input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                        bytes = input.readNBytes((int) stamp.size());
                    }
                    String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                    if (!digest.equals(file.sha256())) throw new IOException("Digest changed during scan");
                    cached += bytes.length;
                }
                if (blobs.put(file.sha256(), new Blob(path, stamp, bytes)) != null) throw new IOException("Duplicate file");
            }
            return new Index(manifest, Map.copyOf(blobs), cached);
        }
    }

    private final HttpServer http;
    private final ThreadPoolExecutor workers;
    private final Semaphore slots;
    private final long rate;
    private final int bufferSize;
    private long availableAt = System.nanoTime();
    private volatile Index index;

    FileService(ServerConfig config, SSLContext tls) throws IOException {
        var endpoint = new InetSocketAddress(config.bind, config.port);
        if (tls == null) {
            http = HttpServer.create(endpoint, 64);
        } else {
            HttpsServer secure = HttpsServer.create(endpoint, 64);
            secure.setHttpsConfigurator(new HttpsConfigurator(tls));
            http = secure;
        }
        int n = config.maxConcurrentDownloads + 4;
        workers = new ThreadPoolExecutor(n, n, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64),
            Thread.ofPlatform().daemon().name("AutoModSync-HTTP-", 1).factory());
        workers.allowCoreThreadTimeOut(true);
        slots = new Semaphore(config.maxConcurrentDownloads);
        rate = config.bytesPerSecond;
        bufferSize = rate == 0 ? 65536 : (int) Math.clamp(rate / 20, 1L, 65536L);
        http.setExecutor(workers);
        http.createContext("/", this::handle);
        http.start();
    }

    int port() { return http.getAddress().getPort(); }

    void publish(Index update) { index = update; }

    @Override public void close() {
        index = null;
        http.stop(0);
        workers.shutdownNow();
    }

    private void handle(HttpExchange request) throws IOException {
        try (request) {
            var headers = request.getResponseHeaders();
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Cache-Control", "no-store");
            String method = request.getRequestMethod();
            if (!method.equals("GET") && !method.equals("HEAD")) {
                headers.set("Allow", "GET, HEAD");
                request.sendResponseHeaders(405, -1);
                return;
            }
            Index current = index;
            if (current == null) {
                unavailable(request);
                return;
            }
            URI uri = request.getRequestURI();
            String path = uri.getRawPath();
            if (uri.isAbsolute() || uri.getRawAuthority() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || path == null) {
                request.sendResponseHeaders(404, -1);
                return;
            }
            if (path.equals(MANIFEST)) {
                headers.set("Content-Type", "application/json; charset=utf-8");
                if (start(request, 200, current.manifest.length)) request.getResponseBody().write(current.manifest);
                return;
            }
            String hash = path.startsWith(FILES) ? path.substring(FILES.length()) : "";
            Blob file = HASH.matcher(hash).matches() ? current.blobs.get(hash) : null;
            if (file == null) {
                request.sendResponseHeaders(404, -1);
            } else if (!slots.tryAcquire()) {
                unavailable(request);
            } else {
                try {
                    download(request, hash, file);
                } finally {
                    slots.release();
                }
            }
        }
    }

    private static boolean start(HttpExchange req, int status, long length) throws IOException {
        boolean head = req.getRequestMethod().equals("HEAD");
        if (head) req.getResponseHeaders().set("Content-Length", Long.toString(length));
        req.sendResponseHeaders(status, head ? -1 : length);
        return !head;
    }

    private static void unavailable(HttpExchange req) throws IOException {
        req.getResponseHeaders().set("Retry-After", "2");
        req.sendResponseHeaders(503, -1);
    }

    private void download(HttpExchange req, String hash, Blob file) throws IOException {
        String etag = "\"" + hash + "\"";
        Headers headers = req.getResponseHeaders(), in = req.getRequestHeaders();
        headers.set("Accept-Ranges", "bytes");
        headers.set("ETag", etag);
        headers.set("Content-Type", "application/java-archive");
        long length = file.stamp.size();
        long first = 0, last = length - 1;
        String range = in.getFirst("Range");
        boolean partial = range != null && (in.getFirst("If-Range") == null || etag.equals(in.getFirst("If-Range")));
        if (partial) {
            var match = RANGE.matcher(range);
            try {
                if (!match.matches() || in.get("Range").size() != 1) throw new NumberFormatException();
                if (match.group(1).isEmpty()) {
                    first = Math.max(0, length - Long.parseLong(match.group(2)));
                } else {
                    first = Long.parseLong(match.group(1));
                    if (!match.group(2).isEmpty()) last = Math.min(last, Long.parseLong(match.group(2)));
                }
                if (first > last) throw new NumberFormatException();
            } catch (NumberFormatException badRange) {
                headers.set("Content-Range", "bytes */" + length);
                req.sendResponseHeaders(416, -1);
                return;
            }
        }

        InputStream source;
        try {
            source = file.open(first);
        } catch (IOException e) {
            unavailable(req);
            return;
        }
        try (source) {
            headers.set("Cache-Control", "private, no-cache, must-revalidate");
            if (etag.equals(in.getFirst("If-None-Match"))) {
                req.sendResponseHeaders(304, -1);
                return;
            }
            if (partial) headers.set("Content-Range", "bytes " + first + "-" + last + "/" + length);
            long remaining = last - first + 1;
            if (!start(req, partial ? 206 : 200, remaining)) return;
            byte[] buffer = new byte[bufferSize];
            while (remaining > 0) {
                int n = source.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (n < 0) throw new IOException("Short mod file");
                throttle(n);
                Index now = index;
                if (now == null || !now.blobs.containsKey(hash)) return;
                req.getResponseBody().write(buffer, 0, n);
                remaining -= n;
            }
        }
    }

    /** Reserve bandwidth across all streams, without holding the lock while sleeping. */
    private void throttle(int count) throws InterruptedIOException {
        if (rate == 0) return;
        long wait;
        synchronized (this) {
            long now = System.nanoTime();
            wait = Math.max(0, availableAt - now);
            availableAt = now + wait + count * 1_000_000_000L / rate;
        }
        try {
            TimeUnit.NANOSECONDS.sleep(wait);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        }
    }
}
