package dev.automodsync.server;
import dev.automodsync.catalog.Catalog;
import dev.automodsync.client.*;
import dev.automodsync.transfer.SyncJob;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import static org.junit.jupiter.api.Assertions.*;

class EndToEndTest {
    @TempDir Path root;
    private Path jar(Path dir,String id,String v,String deps) throws IOException {
        Path jar=Files.createDirectories(dir.resolve("mods")).resolve(id+".jar");
        try (var out=new ZipOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new ZipEntry("META-INF/neoforge.mods.toml"));
            out.write(("modLoader=\"lowcodefml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\""
                    +id+"\"\nversion=\""+v+"\"\n"+deps).getBytes(StandardCharsets.UTF_8));
        }
        return jar;
    }
    private int freePort() throws IOException {
        try(var s=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) { return s.getLocalPort(); }
    }
    @Test void signedPublicationConsentDependencyUpgradeMatchAndRollback() throws Exception {
        Path server=root.resolve("server"),client=root.resolve("client");
        jar(server,"waters","2.0","[[dependencies.waters]]\nmodId=\"corelib\"\ntype=\"required\"\nversionRange=\"[2,)\"\nside=\"BOTH\"\n");
        jar(server,"corelib","2.1","");
        jar(server,"palette","1.2","");
        jar(server,"privatebackend","9","");
        Path old=jar(client,"waters","1.0",""),extra=jar(client,"clientextras","1.1","");
        var cfg=ServerConfig.read(server);
        cfg.port=freePort();cfg.bind="127.0.0.1";cfg.whitelist.add("waters");
        cfg.optional.addAll(Set.of("corelib","palette"));cfg.save(server);
        Files.createDirectories(client.resolve("config/automodsync"));
        Files.writeString(client.resolve("config/automodsync/client.json"),"{\"port\":"+cfg.port+"}");
        try (var s=new SyncServer(server,server.resolve("mods"))) {
            s.reload();
            var first=Preflight.check(client,"127.0.0.1",25565,Map.of());
            assertEquals(3,first.signed().manifest().files().size());
            assertEquals(1,first.options().size());
            assertTrue(first.plan().conflicts().isEmpty());
            assertEquals(Set.of("missing","upgrade"),new HashSet<>(first.plan().changes().stream().map(Catalog.Change::reason).toList()));
            assertEquals(2,Catalog.scan(client.resolve("mods")).files().size());
            assertTrue(ClientConfig.load(client).trustedServers.isEmpty());
            var selected=first.select(Set.of(first.options().getFirst().sha256()));
            assertEquals(3,selected.plan().changes().size());
            selected.settings().autoUpdate=false;
            assertTrue(selected.needsUpdatePermission());
            assertThrows(IOException.class,() -> selected.authorize(client,false));
            assertTrue(ClientConfig.load(client).trustedServers.isEmpty());
            selected.authorize(client,true);
            var job=new SyncJob(client,selected.files(),selected.plan(),3,0,1,false);
            assertEquals(SyncJob.Result.INSTALLED,job.run());
            assertTrue(Files.exists(extra));assertFalse(Files.exists(old));
            var after=Preflight.check(client,"127.0.0.1",25565,Map.of());
            assertFalse(after.needsReview(false));
            assertTrue(after.needsReview(true));
            assertEquals(selected.selected(),after.selected());
            SyncJob.rollback(client);
            assertTrue(Files.exists(old));assertTrue(Files.exists(extra));
            assertEquals(2,Catalog.scan(client.resolve("mods")).files().size());
        }
        assertThrows(IOException.class,() -> Preflight.check(client,"127.0.0.1",25565,Map.of()));
    }
}
