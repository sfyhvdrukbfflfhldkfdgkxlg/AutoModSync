package dev.automodsync.server;

import dev.automodsync.Protocol;
import dev.automodsync.catalog.Catalog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static java.net.http.HttpResponse.BodyHandlers.ofByteArray;
import static org.junit.jupiter.api.Assertions.*;

class ServerTest {
    @TempDir Path dir;

    private Path jar(String name) throws IOException {
        Path path = Files.createDirectories(dir.resolve("mods")).resolve(name + ".jar");
        try (var zip = new ZipOutputStream(Files.newOutputStream(path))) {
            zip.putNextEntry(new ZipEntry("META-INF/neoforge.mods.toml"));
            zip.write(("modLoader=\"lowcodefml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n"
                + "[[mods]]\nmodId=\"" + name + "\"\nversion=\"1.0\"\n").getBytes(StandardCharsets.UTF_8));
            zip.putNextEntry(new ZipEntry("sample.bin"));
            byte[] random = new byte[65536];
            new Random(1337).nextBytes(random);
            zip.write(random);
        }
        return path;
    }

    private ServerConfig settings() throws IOException {
        var config = ServerConfig.read(dir);
        config.bind = "127.0.0.1";
        config.port = 0;
        return config;
    }

    private static HttpRequest request(int port, String path, String... headers) {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10));
        return (headers.length == 0 ? b : b.headers(headers)).GET().build();
    }

    private static HttpResponse<byte[]> get(HttpClient c, int port, String path, String... headers) throws Exception {
        return c.send(request(port, path, headers), ofByteArray());
    }

    @Test void defaultDenyAdminGrantRevocationAndKeyPersistence() throws Exception {
        Path approved = jar("example");
        Path privateJar = jar("backend");
        var config = settings();
        try (var reserved = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
            config.port = reserved.getLocalPort();
        }
        int port = config.port;
        config.externalBaseUrl = "https://example.org/mods/";
        config.save(dir);
        try (var client = HttpClient.newHttpClient(); var server = new SyncServer(dir, approved.getParent())) {
            server.reload();
            var initial = Protocol.verify(get(client, port, FileService.MANIFEST).body(), null, System.currentTimeMillis());
            String pin = initial.fingerprint();
            assertTrue(initial.manifest().files().isEmpty());
            assertTrue(server.status().contains(pin));
            assertEquals(List.of("backend", "example"), server.ids());
            assertEquals("https://example.org/mods/automodsync/v1/files/", initial.manifest().baseUrl());
            assertEquals(404, get(client, port, FileService.FILES + Catalog.inspect(privateJar).artifact().sha256()).statusCode());
            server.add("whitelist", "example");
            var result = Protocol.verify(get(client, port, FileService.MANIFEST).body(), pin, System.currentTimeMillis());
            assertEquals(1, result.manifest().files().size());
            var file = result.manifest().files().getFirst();
            String path = FileService.FILES + file.sha256();
            assertEquals(Catalog.inspect(approved).artifact(), file);
            assertArrayEquals(Files.readAllBytes(approved), get(client, port, path).body());
            assertTrue(server.info("example").contains(file.sha256()));
            assertTrue(server.list(1).getLast().contains("example"));
            server.add("blacklist", "example");
            assertEquals(404, get(client, port, path).statusCode());
            assertThrows(IOException.class, () -> server.add("whitelist", "example"));
            assertTrue(ServerConfig.read(dir).blacklist.contains("example"));
            assertTrue(server.status().contains(pin));
        }
    }

    @Test void bulkWhitelistUsesCurrentFilesAndSettingsAndPersistsOnlyConcreteIds() throws Exception {
        Path mods = jar("existing").getParent();
        Path blocked = jar("blocked");
        var config = settings();
        try (var reserved = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
            config.port = reserved.getLocalPort();
        }
        config.whitelist.add("existing");
        config.clientOnly.addAll(List.of("blocked", "present", "future"));
        config.save(dir);
        try (var client = HttpClient.newHttpClient(); var server = new SyncServer(dir, mods)) {
            server.reload();
            var before = Protocol.verify(get(client, config.port, FileService.MANIFEST).body(),
                    null, System.currentTimeMillis());
            assertEquals(1, before.manifest().files().size());
            // Both changes happened after the last scan, just before the operator ran the command.
            config.blacklist.add("blocked");
            config.save(dir);
            Path present = jar("present");
            jar("unknown");
            assertTrue(server.whitelistAll().getFirst().contains("added=1"));
            var saved = ServerConfig.read(dir);
            assertEquals(Set.of("existing", "present"), saved.whitelist);
            assertEquals(Set.of("blocked"), saved.blacklist);
            var published = Protocol.verify(get(client, config.port, FileService.MANIFEST).body(),
                    before.fingerprint(), System.currentTimeMillis());
            assertEquals(2, published.manifest().files().size());
            assertTrue(published.manifest().files().stream().anyMatch(file ->
                    file.mods().containsKey("present") && file.optional()));
            assertArrayEquals(Files.readAllBytes(present), get(client, config.port,
                    FileService.FILES + Catalog.inspect(present).artifact().sha256()).body());
            assertEquals(404, get(client, config.port,
                    FileService.FILES + Catalog.inspect(blocked).artifact().sha256()).statusCode());
            assertTrue(server.whitelistAll().getFirst().contains("added=0"));

            Path future = jar("future");
            server.reload();
            var reloaded = Protocol.verify(get(client, config.port, FileService.MANIFEST).body(),
                    before.fingerprint(), System.currentTimeMillis());
            assertEquals(published.manifest().files(), reloaded.manifest().files());
            assertEquals(404, get(client, config.port,
                    FileService.FILES + Catalog.inspect(future).artifact().sha256()).statusCode());
            assertTrue(server.whitelistAll().getFirst().contains("added=1"));
            assertEquals(Set.of("existing", "present", "future"), ServerConfig.read(dir).whitelist);
        }
    }

    @Test void streamingRangeCacheValidationAndPathRestrictions() throws Exception {
        Path path = jar("example");
        var local = Catalog.inspect(path);
        var cfg = settings();
        String link = FileService.FILES + local.artifact().sha256();
        byte[] bytes = Files.readAllBytes(path);
        var index = FileService.Index.build(path.getParent(), List.of(local), new byte[]{1}, 0);
        assertEquals(0, index.cachedBytes());
        assertThrows(IOException.class, () -> FileService.Index.build(dir, List.of(local), new byte[]{1}, 0));
        try (var service = new FileService(cfg, null); var client = HttpClient.newHttpClient()) {
            int port = service.port();
            assertEquals(503, get(client, port, FileService.MANIFEST).statusCode());
            service.publish(index);
            var range = get(client, port, link, "Range", "bytes=51-103");
            assertEquals(206, range.statusCode());
            assertEquals("bytes 51-103/" + bytes.length, range.headers().firstValue("Content-Range").orElseThrow());
            assertArrayEquals(Arrays.copyOfRange(bytes, 51, 104), range.body());
            assertArrayEquals(Arrays.copyOfRange(bytes, 257, bytes.length),
                get(client, port, link, "Range", "bytes=257-").body());
            assertArrayEquals(Arrays.copyOfRange(bytes, bytes.length - 20, bytes.length),
                get(client, port, link, "Range", "bytes=-20").body());
            assertEquals(304, get(client, port, link, "If-None-Match", range.headers().firstValue("ETag").orElseThrow()).statusCode());
            assertEquals(200, get(client, port, link, "Range", "bytes=20-", "If-Range", "\"old\"").statusCode());
            var head = client.send(HttpRequest.newBuilder(request(port, link).uri()).HEAD().build(), ofByteArray());
            assertEquals(bytes.length, head.headers().firstValueAsLong("Content-Length").orElseThrow());
            assertEquals(0, head.body().length);
            assertEquals(405, client.send(HttpRequest.newBuilder(request(port, link).uri()).DELETE().build(), ofByteArray()).statusCode());
            for (String bad : List.of("bytes=3-2", "bytes=1-2,3-4", "bytes=-0", "bytes=-", "bytes=999999999999999999999-")) {
                assertEquals(416, get(client, port, link, "Range", bad).statusCode());
            }
            for (String bad : List.of("../server.json", "%2e%2e%2fsigning.key", "example.jar", "0".repeat(64),
                local.artifact().sha256() + "?key=1", local.artifact().sha256() + "/")) {
                assertEquals(404, get(client, port, FileService.FILES + bad).statusCode());
            }
            service.publish(FileService.Index.build(path.getParent(), List.of(local), new byte[]{1}, 1 << 20));
            assertEquals(bytes.length, FileService.Index.build(path.getParent(), List.of(local), new byte[]{1}, 1 << 20).cachedBytes());
            Files.writeString(path, "changed");
            assertEquals(503, get(client, port, link).statusCode());
        }
    }

    @Test void periodicScanPicksUpFilesAndRevokesMissingJars() throws Exception {
        Path mods = Files.createDirectory(dir.resolve("mods"));
        var config = settings();
        try (var reserved = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
            config.port = reserved.getLocalPort();
        }
        config.whitelist.add("newmod");
        config.save(dir);
        try (var client = HttpClient.newHttpClient(); var server = new SyncServer(dir, mods)) {
            server.reload();
            var first = Protocol.verify(get(client, config.port, FileService.MANIFEST).body(), null, System.currentTimeMillis());
            assertTrue(first.manifest().files().isEmpty());
            Path path = jar("newmod");
            server.poll(System.nanoTime() + TimeUnit.MINUTES.toNanos(2));
            var found = Protocol.verify(get(client, config.port, FileService.MANIFEST).body(),
                first.fingerprint(), System.currentTimeMillis());
            assertEquals(1, found.manifest().files().size());
            String link = FileService.FILES + found.manifest().files().getFirst().sha256();
            assertArrayEquals(Files.readAllBytes(path), get(client, config.port, link).body());
            server.poll(System.nanoTime() + TimeUnit.HOURS.toNanos(2));
            var refreshed = Protocol.verify(get(client, config.port, FileService.MANIFEST).body(),
                first.fingerprint(), System.currentTimeMillis());
            assertTrue(refreshed.manifest().generatedAt() >= found.manifest().generatedAt());
            Files.delete(path);
            server.poll(System.nanoTime() + TimeUnit.HOURS.toNanos(3));
            assertEquals(404, get(client, config.port, link).statusCode());
        }
    }

    @Test void concurrentBandwidthSharedAcrossResponses() throws Exception {
        Path path = jar("parallel");
        var local = Catalog.inspect(path);
        var cfg = settings();
        cfg.bytesPerSecond = 131072;
        String link = FileService.FILES + local.artifact().sha256();
        try (var service = new FileService(cfg, null); var client = HttpClient.newHttpClient()) {
            service.publish(FileService.Index.build(path.getParent(), List.of(local), new byte[]{1}, 1 << 20));
            long start = System.nanoTime();
            var a = client.sendAsync(request(service.port(), link), ofByteArray());
            var b = client.sendAsync(request(service.port(), link), ofByteArray());
            assertArrayEquals(Files.readAllBytes(path), a.get(10, TimeUnit.SECONDS).body());
            assertArrayEquals(Files.readAllBytes(path), b.get(10, TimeUnit.SECONDS).body());
            assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(800));
        }
    }

    @Test void configurationValidationAndNoSilentKeyReset() throws Exception {
        var cfg = ServerConfig.read(dir);
        assertTrue(cfg.whitelist.isEmpty() && cfg.optional.isEmpty() && cfg.forced.isEmpty());
        assertEquals(25566, cfg.port);
        cfg.externalBaseUrl = "http://example.com";
        assertThrows(IOException.class, () -> cfg.save(dir));
        cfg.externalBaseUrl = "";
        cfg.tlsKeyStore = "../outside.p12";
        assertThrows(IOException.class, () -> cfg.save(dir));
        Files.writeString(dir.resolve("server.json"), "{\"blacklst\":[\"example\"]}");
        assertThrows(IOException.class, () -> ServerConfig.read(dir));
        Files.writeString(dir.resolve("signing.key"), "corrupt");
        assertThrows(IOException.class, () -> Identity.load(dir));
        assertEquals("corrupt", Files.readString(dir.resolve("signing.key")));
    }

    @Test void tlsUsingTemporaryPkcs12AndTrustedClient() throws Exception {
        var cfg = settings();
        cfg.tlsKeyStore = "test.p12";
        Path file = dir.resolve(cfg.tlsKeyStore);
        String password = "temporary-test-pass";
        var tool = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows")
            ? "keytool.exe" : "keytool");
        var keytool = new ProcessBuilder(tool.toString(), "-genkeypair", "-alias", "local", "-keyalg", "EC",
            "-storetype", "PKCS12", "-keystore", file.toString(), "-storepass", password, "-dname", "CN=localhost",
            "-validity", "1", "-ext", "SAN=ip:127.0.0.1").redirectErrorStream(true).start();
        assertTrue(keytool.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, keytool.exitValue(), new String(keytool.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> Identity.tls(dir, cfg, null));
        var store = KeyStore.getInstance(file.toFile(), password.toCharArray());
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        var tls = SSLContext.getInstance("TLS");
        tls.init(null, trust.getTrustManagers(), null);
        try (var service = new FileService(cfg, Identity.tls(dir, cfg, password));
             var client = HttpClient.newBuilder().sslContext(tls).build()) {
            byte[] body = "{\"test\":1}".getBytes(StandardCharsets.UTF_8);
            service.publish(FileService.Index.build(Files.createDirectory(dir.resolve("mods")), List.of(), body, 0));
            var req = HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + service.port() + FileService.MANIFEST))
                .timeout(Duration.ofSeconds(10)).GET().build();
            assertArrayEquals(body, client.send(req, ofByteArray()).body());
        }
    }
}
