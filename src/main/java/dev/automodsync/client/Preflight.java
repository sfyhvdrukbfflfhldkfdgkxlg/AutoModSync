package dev.automodsync.client;

import dev.automodsync.Protocol;
import dev.automodsync.Protocol.Artifact;
import dev.automodsync.Protocol.Verified;
import dev.automodsync.catalog.Catalog;
import dev.automodsync.catalog.Catalog.Plan;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

/** Networking is independent of the Minecraft handshake. No local inventory is transmitted. */
public final class Preflight {
    private Preflight() {}

    public record Review(String address, URI files, ClientConfig settings, Verified signed,
                         Catalog.Scan scan, Map<String,String> runtime, Set<String> selected, Plan plan) {
        public List<Artifact> options() {
            return signed.manifest().files().stream().filter(Artifact::optional).toList();
        }
        public Review select(Set<String> hashes) {
            Plan p=Catalog.plan(scan,signed.manifest().files(),hashes,runtime);
            long total=p.changes().stream().mapToLong(c -> c.target().size()).sum();
            if (total>settings.maxDownloadBytes) {
                var errors=new ArrayList<>(p.conflicts());
                errors.add("maxDownloadBytes exceeded: "+total);
                p=new Plan(p.changes(),List.copyOf(errors),p.warnings());
            }
            return new Review(address,files,settings,signed,scan,runtime,Set.copyOf(hashes),p);
        }
        public boolean needsUpdatePermission() {
            return !settings.autoUpdate && plan.changes().stream().anyMatch(c -> !c.previous().isEmpty());
        }
        public void authorize(Path game, boolean allowUpdatesOnce) throws IOException {
            if (!plan.conflicts().isEmpty()) throw new IOException("Conflicting mods");
            if (needsUpdatePermission() && !allowUpdatesOnce) throw new IOException("Version updates disabled");
            var ids=options().stream().filter(a -> selected.contains(a.sha256()))
                    .flatMap(a -> a.mods().keySet().stream()).collect(Collectors.toSet());
            ClientConfig.authorize(game,address,signed.fingerprint(),ids);
        }
        public boolean needsReview(boolean explicit) {
            return !plan.changes().isEmpty() || !plan.conflicts().isEmpty()
                    || ((explicit || settings.showOptionalOnJoin) && !options().isEmpty());
        }
    }

    public static Review check(Path game, String host, int port, Map<String,String> runtime)
            throws IOException, InterruptedException {
        ClientConfig c=ClientConfig.load(game);
        if (!c.enabled) return null;
        String address=ClientConfig.key(host,port);
        URI endpoint=c.manifestUrl(host,port);
        String pin=c.trustedServers.get(address);
        boolean mustRespond=pin!=null || c.endpoints.containsKey(address);
        Verified verified=fetch(endpoint,pin,c.probeTimeoutMillis,mustRespond);
        if (verified==null) return null;
        String base=verified.manifest().baseUrl();
        URI files=base.isEmpty() ? endpoint.resolve("files/") : Protocol.endpoint(base);
        Catalog.Scan scan=Catalog.scan(game.resolve("mods"));
        Set<String> preferred=c.selectedOptionalIds.getOrDefault(address,Set.of());
        var selected=verified.manifest().files().stream().filter(a -> a.optional()
                && !Collections.disjoint(a.mods().keySet(),preferred)).map(Artifact::sha256).collect(Collectors.toSet());
        return new Review(address,files,c,verified,scan,Map.copyOf(runtime),Set.of(),null).select(selected);
    }

    static Verified fetch(URI endpoint,String pin,int timeout,boolean mustRespond) throws IOException,InterruptedException {
        Duration limit=Duration.ofMillis(timeout);
        HttpRequest request=HttpRequest.newBuilder(endpoint).timeout(limit)
                .header("Accept","application/json").header("User-Agent","AutoModSync/1").GET().build();
        HttpResponse<byte[]> res;
        try (HttpClient client=HttpClient.newBuilder().connectTimeout(limit)
                .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1).build()) {
            var future=client.sendAsync(request,info -> new LimitedBody());
            try {
                res=future.get(timeout,TimeUnit.MILLISECONDS);
            } catch (TimeoutException | ExecutionException e) {
                if (!mustRespond) return null;
                Throwable cause=e.getCause()==null ? e : e.getCause();
                throw new IOException("Manifest unavailable: "+cause,cause);
            } finally {
                if (!future.isDone()) future.cancel(true);
            }
        }
        if (!mustRespond && (res.statusCode()==404 || res.statusCode()==204)) return null;
        if (res.statusCode()!=200) throw new IOException("Manifest HTTP "+res.statusCode());
        return Protocol.verify(res.body(),pin,System.currentTimeMillis());
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body=new CompletableFuture<>();
        private final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        public CompletionStage<byte[]> getBody() { return body; }
        public void onSubscribe(Flow.Subscription s) { subscription=s; s.request(1); }
        public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                if (buffer.remaining()>Protocol.MAX_BODY-bytes.size()) {
                    subscription.cancel();
                    onError(new IOException("Manifest too large")); return;
                }
                byte[] part=new byte[buffer.remaining()]; buffer.get(part); bytes.writeBytes(part);
            }
            subscription.request(1);
        }
        public void onError(Throwable t) { body.completeExceptionally(t); }
        public void onComplete() { body.complete(bytes.toByteArray()); }
    }
}
