package dev.automodsync.client;

import dev.automodsync.Protocol;
import dev.automodsync.Protocol.Artifact;
import dev.automodsync.Protocol.Dependency;
import dev.automodsync.Protocol.Manifest;
import dev.automodsync.catalog.Catalog;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Protocol and dependency scale only. This does not emulate thousands of loaded mods. */
class PackScaleTest {
    @Test void signsAndPlansTwoThousandLinkedEntries() throws Exception {
        int n=2048;
        var remote=new ArrayList<Artifact>();
        var local=new ArrayList<Catalog.Local>();
        for (int i=0;i<n;i++) {
            var d=new Dependency("fixture"+((i+1)%n),"[1,2)",false);
            var a=new Artifact(Map.of("fixture"+i,"1.0"),List.of(d),1200000L,
                    String.format(Locale.ROOT,"%064x",i),i!=0);
            remote.add(a);
            if (i%2==0) local.add(new Catalog.Local(java.nio.file.Path.of("fixture"+i+".jar"),a));
        }
        long now=System.currentTimeMillis();
        var manifest=new Manifest(Protocol.VERSION,"Scale",now,"",remote,List.of());
        var signed=Protocol.sign(manifest,KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
        var verified=Protocol.verify(Protocol.GSON.toJson(signed).getBytes(StandardCharsets.UTF_8),null,now);
        var changes=Catalog.plan(new Catalog.Scan(local,List.of()),verified.manifest().files(),Set.of());
        assertEquals(n/2,changes.changes().size());
        assertTrue(changes.conflicts().isEmpty());
        assertTrue(changes.changes().stream().allMatch(c -> c.reason().equals("missing")));
    }
}
