package dev.automodsync.server;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** The persistent signing identity is independent from the renewable HTTPS certificate. */
final class Identity {
    private Identity() {}

    static KeyPair load(Path folder) throws IOException, GeneralSecurityException {
        Path target = folder.resolve("signing.key");
        if (Files.notExists(target, NOFOLLOW_LINKS)) {
            KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            Base64.Encoder encoder = Base64.getEncoder();
            Path tmp = folder.getFileSystem().supportedFileAttributeViews().contains("posix")
                ? Files.createTempFile(folder, ".signing-", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                : Files.createTempFile(folder, ".signing-", ".tmp");
            try {
                Files.writeString(tmp, encoder.encodeToString(pair.getPublic().getEncoded()) + "\n"
                    + encoder.encodeToString(pair.getPrivate().getEncoded()) + "\n");
                Files.move(tmp, target);
                return pair;
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        if (!Files.isRegularFile(target, NOFOLLOW_LINKS) || Files.size(target) > 4096) {
            throw new IOException("Invalid signing.key");
        }
        var lines = Files.readAllLines(target);
        if (lines.size() != 2) throw new IOException("Damaged signing.key");
        KeyFactory factory = KeyFactory.getInstance("Ed25519");
        KeyPair loaded = new KeyPair(
            factory.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(lines.getFirst()))),
            factory.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(lines.getLast()))));
        Signature check = Signature.getInstance("Ed25519");
        check.initSign(loaded.getPrivate());
        byte[] test = check.sign();
        check.initVerify(loaded.getPublic());
        if (!check.verify(test)) throw new GeneralSecurityException("Mismatched signing keys");
        return loaded;
    }

    static SSLContext tls(Path folder, ServerConfig config, String env) throws IOException, GeneralSecurityException {
        if (config.tlsKeyStore.isEmpty()) return null;
        Path keystore = folder.resolve(config.tlsKeyStore);
        if (!Files.isRegularFile(keystore, NOFOLLOW_LINKS)) throw new IOException("TLS keystore missing");
        if (env == null || env.isEmpty()) throw new IOException("Missing environment variable " + config.tlsPasswordEnv);
        char[] password = env.toCharArray();
        try (InputStream input = Files.newInputStream(keystore, NOFOLLOW_LINKS)) {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(input, password);
            KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(store, password);
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(factory.getKeyManagers(), null, null);
            return tls;
        } finally {
            Arrays.fill(password, '\0');
        }
    }
}
