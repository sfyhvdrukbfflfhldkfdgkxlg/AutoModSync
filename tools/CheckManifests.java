import com.google.gson.Gson;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;

/** Exercise the shipped JARs as isolated peers. Run on Java 25 with Gson on the class path. */
public class CheckManifests {
    record Peer(String file, String minecraft, Class<?> protocol, byte[] manifest) {}

    static Peer load(Path jar, long now, KeyPair key, URLClassLoader loader) throws Exception {
        String file = jar.getFileName().toString();
        String game;
        try (JarFile z = new JarFile(jar.toFile())) {
            game = z.getManifest().getMainAttributes().getValue("Minecraft-Version");
            if (game == null && file.equals("AutoModSync-1.21.1-1.0.0.jar")) game = "1.21.1";
            if (game == null || !file.startsWith("AutoModSync-" + game + "-"))
                throw new IllegalArgumentException("Invalid game metadata in " + file);
        }
        Class<?> protocol = loader.loadClass("dev.automodsync.Protocol");
        Class<?> data = loader.loadClass(protocol.getName() + "$Manifest");
        int version = protocol.getField("VERSION").getInt(null);
        Object payload = data.getConstructor(int.class,String.class,long.class,String.class,List.class,List.class)
                .newInstance(version,"Matrix",now,"",List.of(),List.of());
        Object envelope = protocol.getMethod("sign",data,KeyPair.class).invoke(null,payload,key);
        return new Peer(file,game,protocol,new Gson().toJson(envelope).getBytes(StandardCharsets.UTF_8));
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Expected a directory of AutoModSync release JARs");
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        long now = System.currentTimeMillis();
        var peers = new ArrayList<Peer>();
        var loaders = new ArrayList<URLClassLoader>();
        try (var paths = Files.list(Path.of(args[0]))) {
            for (Path jar : paths.filter(p -> p.getFileName().toString().matches("AutoModSync-.*\\.jar")).sorted().toList()) {
                var loader = new URLClassLoader(new URL[]{jar.toUri().toURL()},CheckManifests.class.getClassLoader());
                loaders.add(loader);
                peers.add(load(jar,now,keys,loader));
            }
            if (peers.size() < 2) throw new IllegalArgumentException("At least two JARs required");
            int accepted = 0, refused = 0;
            for (Peer client : peers) {
                var verify = client.protocol.getMethod("verify",byte[].class,String.class,long.class);
                for (Peer server : peers) {
                    String pair = client.file + " <- " + server.file;
                    boolean compatible = client.minecraft.equals(server.minecraft);
                    try {
                        verify.invoke(null,server.manifest,null,now);
                        if (!compatible) throw new AssertionError("Unexpected acceptance " + pair);
                        accepted++;
                    } catch (InvocationTargetException ex) {
                        if (compatible || !(ex.getCause() instanceof IOException io)
                                || !(io.getMessage().startsWith("Minecraft version mismatch")
                                || io.getMessage().equals("Incompatible protocol")))
                            throw new AssertionError("Unexpected failure " + pair,ex.getCause());
                        refused++;
                    }
                }
            }
            System.out.printf("%d JARs, %d pairs, %d accepted, %d refused%n",peers.size(),accepted+refused,accepted,refused);
        } finally {
            for (var loader : loaders) loader.close();
        }
    }
}
