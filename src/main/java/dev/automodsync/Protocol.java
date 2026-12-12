package dev.automodsync;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;
import java.util.regex.Pattern;

/** Both ends sign and verify the original UTF-8 body. Never reserialize before verification. */
public final class Protocol {
    private Protocol() {}
    // The original unversioned-game manifest was shipped only for Minecraft 1.21.1.
    // Other targets use wire version 2 so a legacy client cannot ignore the new field.
    private static final String LEGACY_GAME = "1.21.1";
    public static final int VERSION = LEGACY_GAME.equals(BuildTarget.MINECRAFT) ? 1 : 2;
    public static final int MAX_BODY = 12 * 1024 * 1024;
    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    public static final String PREFIX = "/automodsync/v1/";
    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_]{1,63}");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> RESERVED = Set.of("minecraft","neoforge","automodsync","forge",
            "fml","javafml","lowcodefml","java","modlauncher");
    public record Dependency(String id, String range, boolean incompatible, boolean optional) {
        public Dependency(String id, String range, boolean incompatible) { this(id,range,incompatible,false); }
    }
    public record Artifact(Map<String,String> mods, List<Dependency> dependencies, long size,
                           String sha256, boolean optional, Map<String,String> provides) {
        public Artifact(Map<String,String> mods, List<Dependency> dependencies, long size,
                        String sha256, boolean optional) { this(mods,dependencies,size,sha256,optional,Map.of()); }
    }
    public record Manifest(int protocol, String serverName, long generatedAt, String baseUrl,
                           List<Artifact> files, List<String> warnings, String minecraftVersion) {
        public Manifest(int protocol, String serverName, long generatedAt, String baseUrl,
                        List<Artifact> files, List<String> warnings) {
            this(protocol,serverName,generatedAt,baseUrl,files,warnings,BuildTarget.MINECRAFT);
        }
    }
    public record Envelope(String payload, String publicKey, String signature) {}
    public record Verified(Manifest manifest, String fingerprint) {}

    public static String fingerprint(PublicKey key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getEncoded()));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    public static Envelope sign(Manifest manifest, KeyPair keys) throws IOException {
        validate(manifest);
        byte[] bytes = GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8);
        require(bytes.length <= MAX_BODY * 3 / 4 - 1024, "Manifest too large");
        try {
            Signature signature = Signature.getInstance("Ed25519");
            signature.initSign(keys.getPrivate());
            signature.update(bytes);
            var encoder = Base64.getEncoder();
            return new Envelope(encoder.encodeToString(bytes), encoder.encodeToString(keys.getPublic().getEncoded()),
                    encoder.encodeToString(signature.sign()));
        } catch (GeneralSecurityException e) { throw new IOException("Signing failed", e); }
    }

    public static Verified verify(byte[] body, String pin, long now) throws IOException {
        require(body.length > 0 && body.length <= MAX_BODY, "Manifest size limit");
        try {
            Envelope e = GSON.fromJson(new String(body, StandardCharsets.UTF_8), Envelope.class);
            require(e != null && e.publicKey().length() <= 128 && e.signature().length() <= 128, "Bad envelope");
            var decoder = Base64.getDecoder();
            byte[] encoded = decoder.decode(e.publicKey());
            PublicKey key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encoded));
            require(Arrays.equals(encoded, key.getEncoded()), "Non-canonical Ed25519 public key");
            String actual = fingerprint(key);
            require(pin == null || actual.equalsIgnoreCase(pin), "Server key changed! SHA-256 " + actual);
            byte[] payload = decoder.decode(e.payload());
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(payload);
            require(verifier.verify(decoder.decode(e.signature())), "Invalid Ed25519 signature");
            Manifest m = GSON.fromJson(new String(payload, StandardCharsets.UTF_8), Manifest.class);
            validate(m);
            require(m.generatedAt() >= now - 86_400_000L && m.generatedAt() <= now + 300_000L,
                    "Expired manifest or incorrect system time");
            return new Verified(m, actual);
        } catch (GeneralSecurityException | RuntimeException | StackOverflowError bad) {
            throw new IOException("Unusable signed manifest", bad);
        }
    }

    public static void validate(Manifest m) throws IOException {
        require(m != null && (m.protocol()==1 || m.protocol()==2), "Incompatible protocol");
        String game=m.minecraftVersion();
        if (m.protocol()==1) {
            require(game==null || LEGACY_GAME.equals(game), "Invalid legacy Minecraft version");
            game=LEGACY_GAME;
        }
        require(safe(game,64) && !game.isBlank(), "Missing or invalid Minecraft version");
        require(BuildTarget.MINECRAFT.equals(game),
                "Minecraft version mismatch (server " + game + ", client " + BuildTarget.MINECRAFT + ")");
        require(m.protocol()==VERSION, "Incompatible protocol");
        require(safe(m.serverName(),128) && !m.serverName().isBlank(), "Bad server name");
        require(safe(m.baseUrl(),2048), "Invalid download URL");
        if (!m.baseUrl().isEmpty()) {
            URI base = endpoint(m.baseUrl());
            require("https".equalsIgnoreCase(base.getScheme()) && m.baseUrl().endsWith("/"), "Expected HTTPS file directory");
        }
        require(m.files()!=null && m.files().size()<=4096 && m.warnings()!=null && m.warnings().size()<=128,
                "Too many files or warnings");
        for (String s : m.warnings()) require(safe(s,256),"Invalid warning");
        Set<String> seen = new HashSet<>(), hashes = new HashSet<>();
        for (Artifact a : m.files()) {
            require(a!=null && a.sha256()!=null && HASH.matcher(a.sha256()).matches() && hashes.add(a.sha256())
                    && a.size()>0 && a.size()<=4L*1024*1024*1024, "Bad file size or SHA-256");
            require(a.mods()!=null && !a.mods().isEmpty() && a.mods().size()<=128
                    && a.provides()!=null && a.provides().size()<=256, "Invalid mod table");
            for (var ids : List.of(a.mods(),a.provides())) {
                for (var item : ids.entrySet()) {
                    String id = item.getKey(), version = item.getValue();
                    require(id!=null && ID.matcher(id).matches() && !RESERVED.contains(id)
                            && safe(version,128) && !version.isBlank(), "Invalid or protected mod ID/version");
                    if (ids == a.mods()) require(seen.add(id),"Duplicate mod ID: "+id);
                }
            }
            require(a.dependencies()!=null && a.dependencies().size()<=512, "Dependency limit exceeded");
            for (var dep : a.dependencies()) {
                require(dep!=null && dep.id()!=null && ID.matcher(dep.id()).matches() && safe(dep.range(),256),
                        "Bad dependency declaration");
            }
        }
    }

    public static URI endpoint(String value) throws IOException {
        try {
            URI uri = URI.create(value);
            require(("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost()!=null && uri.getPort()!=0 && uri.getPort()<=65535
                    && uri.getRawUserInfo()==null && uri.getRawQuery()==null && uri.getRawFragment()==null
                    && uri.normalize().equals(uri) && !uri.getRawPath().contains("%")
                    && !Arrays.asList(uri.getRawPath().split("/")).contains(".."),"Invalid endpoint URI");
            return uri;
        } catch (IllegalArgumentException e) { throw new IOException("Invalid endpoint URI", e); }
    }
    private static boolean safe(String s, int max) {
        return s!=null && s.length()<=max && s.chars().noneMatch(c -> Character.isISOControl(c)
                || Character.getType(c)==Character.FORMAT || c=='§');
    }
    private static void require(boolean ok, String message) throws IOException {
        if (!ok) throw new IOException(message);
    }
}
