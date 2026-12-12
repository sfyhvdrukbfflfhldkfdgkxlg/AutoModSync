package dev.automodsync.client;
import com.sun.net.httpserver.HttpServer;
import dev.automodsync.BuildTarget;
import dev.automodsync.Protocol;
import dev.automodsync.Protocol.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ProtocolTest {
    @TempDir Path game;
    private final long now=System.currentTimeMillis();
    private KeyPair pair;
    @BeforeEach void keys() throws Exception { pair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); }
    Manifest manifest(long created) { return new Manifest(Protocol.VERSION,"River",created,"",List.of(),List.of()); }
    byte[] bytes(Envelope e) { return Protocol.GSON.toJson(e).getBytes(StandardCharsets.UTF_8); }

    /** Simulate a correctly signed message emitted by another game build or a legacy server. */
    private byte[] signedByPeer(int protocol, String minecraft) throws Exception {
        var peer=new Manifest(protocol,"River",now,"",List.of(),List.of(),minecraft);
        byte[] raw=Protocol.GSON.toJson(peer).getBytes(StandardCharsets.UTF_8);
        var signer=Signature.getInstance("Ed25519");
        signer.initSign(pair.getPrivate());
        signer.update(raw);
        var encoder=Base64.getEncoder();
        return bytes(new Envelope(encoder.encodeToString(raw),encoder.encodeToString(pair.getPublic().getEncoded()),
                encoder.encodeToString(signer.sign())));
    }

    @Test void signedManifestRequiresExactlyTheSameMinecraftBuild() throws Exception {
        String pin=Protocol.fingerprint(pair.getPublic());
        var local=Protocol.verify(bytes(Protocol.sign(manifest(now),pair)),pin,now).manifest();
        assertEquals(BuildTarget.MINECRAFT,local.minecraftVersion());
        assertEquals("1.21.1".equals(BuildTarget.MINECRAFT) ? 1 : 2,local.protocol());
        for (String game : List.of("1.21","1.21.1","1.21.10","1.21.11","26.1","26.1.1","26.1.2","26.4","")) {
            if (game.equals(BuildTarget.MINECRAFT)) continue;
            byte[] other=signedByPeer("1.21.1".equals(game) ? 1 : 2,game);
            assertThrows(IOException.class,() -> Protocol.verify(other,pin,now));
        }
        assertThrows(IOException.class,() -> Protocol.verify(signedByPeer(1,"1.21.2"),pin,now));
        assertThrows(IOException.class,() -> Protocol.verify(signedByPeer(2,null),pin,now));
        assertThrows(IOException.class,() -> Protocol.verify(signedByPeer(3,BuildTarget.MINECRAFT),pin,now));
    }

    @Test void onlyOriginalMinecraftTargetAcceptsUntaggedLegacyManifest() throws Exception {
        byte[] legacy=signedByPeer(1,null);
        if ("1.21.1".equals(BuildTarget.MINECRAFT)) {
            assertEquals(1,Protocol.verify(legacy,null,now).manifest().protocol());
        } else {
            assertThrows(IOException.class,() -> Protocol.verify(legacy,null,now));
        }
    }

    @Test void signatureTamperPinMismatchAndFreshness() throws Exception {
        var good=Protocol.sign(manifest(now),pair);
        String pin=Protocol.fingerprint(pair.getPublic());
        assertEquals(manifest(now),Protocol.verify(bytes(good),pin,now).manifest());
        assertThrows(IOException.class,() -> Protocol.verify(bytes(good),"0".repeat(64),now));
        var other=Protocol.sign(manifest(now-1),pair);
        var changed=new Envelope(other.payload(),good.publicKey(),good.signature());
        assertThrows(IOException.class,() -> Protocol.verify(bytes(changed),pin,now));
        assertThrows(IOException.class,() -> Protocol.verify(bytes(good),null,now+86_400_001L));
        assertThrows(IOException.class,() -> Protocol.verify(bytes(good),null,now-300_001L));
        assertThrows(IOException.class,() -> Protocol.verify("{\"payload\":1}".getBytes(),null,now));
    }
    @Test void deniesProtectedDuplicateAndPathLikeIds() throws Exception {
        for (String id : List.of("automodsync","neoforge","../evil","bad/icon","invalid§6")) {
            var bad=new Artifact(Map.of(id,"1.0"),List.of(),25,"a".repeat(64),false);
            assertThrows(IOException.class,() -> Protocol.validate(new Manifest(Protocol.VERSION,"River",now,"",List.of(bad),List.of())));
        }
        var file=new Artifact(Map.of("river","1"),List.of(),1,"a".repeat(64),false);
        assertThrows(IOException.class,() -> Protocol.validate(new Manifest(Protocol.VERSION,"River",now,"",List.of(file,file),List.of())));
        for (String url:List.of("file:///C:/","http://cdn.example.org/","https://user@host.tld/","https://host.tld/../",
                "https://host.tld/%2e%2e/","https://host.tld/mods?a=/")) {
            assertThrows(IOException.class,() -> Protocol.validate(new Manifest(Protocol.VERSION,"River",now,url,List.of(file),List.of())));
        }
    }
    @Test void configAndOneShotReconnect() throws Exception {
        var c=ClientConfig.load(game);
        assertEquals("http://[::1]:25566/automodsync/v1/manifest",c.manifestUrl("::1",25565).toString());
        assertEquals("[::1]:25565",ClientConfig.key("::1",25565));
        c.requireHttps=true;
        c.endpoints.put("play.example:25565","https://cdn.example/ams/manifest");
        assertEquals("https://cdn.example/ams/manifest",c.manifestUrl("PLAY.EXAMPLE",25565).toString());
        c.endpoints.put("play.example:25565","http://cdn.example/ams/manifest");
        assertThrows(IOException.class,() -> c.manifestUrl("play.example",25565));
        String pin=Protocol.fingerprint(pair.getPublic());
        var r=new ClientConfig.Rejoin("play.example:25565","Lake",pin,now);
        ClientConfig.schedule(game,r);
        assertEquals(r,ClientConfig.consume(game));
        assertNull(ClientConfig.consume(game));
        ClientConfig.schedule(game,new ClientConfig.Rejoin("x","x",pin,now-86_401_000L));
        assertNull(ClientConfig.consume(game));
        ClientConfig.authorize(game,r.address(),pin,Set.of("optional"));
        assertThrows(IOException.class,() -> ClientConfig.authorize(game,r.address(),"0".repeat(64),Set.of()));
        assertEquals(pin,ClientConfig.load(game).trustedServers.get(r.address()));
    }
    @Test void httpIsGetOnlyAndNeverFollowsRedirects() throws Exception {
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        URI url=URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/manifest");
        byte[] body=bytes(Protocol.sign(manifest(now),pair));
        server.createContext("/manifest",x -> {
            try(x) {
                if(!x.getRequestMethod().equals("GET") || x.getRequestBody().read()!=-1 || x.getRequestURI().getQuery()!=null)
                    x.sendResponseHeaders(400,-1);
                else { x.sendResponseHeaders(200,body.length);x.getResponseBody().write(body); }
            }
        });
        server.createContext("/moved",x -> {
            try(x) {x.getResponseHeaders().set("Location",url.toString());x.sendResponseHeaders(302,-1);}
        });
        server.start();
        try {
            assertEquals("River",Preflight.fetch(url,null,5000,true).manifest().serverName());
            assertThrows(IOException.class,() -> Preflight.fetch(url.resolve("moved"),null,5000,true));
            assertNull(Preflight.fetch(url.resolve("absent"),null,5000,false));
            assertThrows(IOException.class,() -> Preflight.fetch(url.resolve("absent"),null,5000,true));
        } finally { server.stop(0); }
    }
    @Test void shippedDefaultMatchesGeneratedFileAndDisabledMeansNoProbe() throws Exception {
        var c=ClientConfig.load(game);
        assertEquals(Protocol.GSON.toJsonTree(c),Protocol.GSON.toJsonTree(Protocol.GSON.fromJson(
                Files.readString(Path.of("defaults/client.json")),ClientConfig.class)));
        c.enabled=false; c.save(game);
        assertNull(Preflight.check(game,"invalid.local",25565,Map.of()));
    }
}
