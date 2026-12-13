package dev.automodsync.catalog;

import dev.automodsync.Protocol.Artifact;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** A dependency's side is not a declaration of the owning mod's side. Read @Mod entry points directly. */
final class Sides extends ClassVisitor {
    enum Side { SERVER, CLIENT, BOTH, UNKNOWN, UNREADABLE }
    record Inspection(Side side, Set<String> clientIds) {}
    private static final Inspection UNREADABLE = new Inspection(Side.UNREADABLE, Set.of());
    private static final String MOD = "Lnet/neoforged/fml/common/Mod;";
    private static final byte[] MARKER = MOD.getBytes(StandardCharsets.US_ASCII);
    private static final int CLIENT = 1;
    private static final int SERVER = 2;
    private final Map<String, Integer> masks = new HashMap<>();

    private Sides() {
        super(Opcodes.ASM9);
    }

    static Inspection inspect(Path path, Artifact expected) {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return UNREADABLE;
        var visitor = new Sides();
        try {
            Metadata current = Metadata.read(path, visitor);
            if (!current.mods().equals(expected.mods()) || !current.provides().equals(expected.provides()) ||
                    !current.dependencies().equals(expected.dependencies())) return UNREADABLE;
        } catch (IOException badClass) {
            return UNREADABLE;
        }
        var ids = expected.mods().keySet();
        if (visitor.masks.containsValue(SERVER)) return new Inspection(Side.SERVER, Set.of());
        Side side = Side.UNKNOWN;
        if (ids.stream().allMatch(id -> visitor.masks.getOrDefault(id, 0) == CLIENT)) side = Side.CLIENT;
        else if (ids.stream().allMatch(id -> visitor.masks.getOrDefault(id, 0) == (CLIENT | SERVER))) side = Side.BOTH;
        // Preserve per-ID evidence, including JarJar entries, for the stricter bulk grant.
        var clientIds = visitor.masks.entrySet().stream().filter(e -> (e.getValue() & CLIENT) != 0)
                .map(Map.Entry::getKey).collect(Collectors.toUnmodifiableSet());
        return new Inspection(side, clientIds);
    }

    void readClass(byte[] bytes) {
        // Most classes are not entry points. Avoid parsing every method table in a large pack.
        outer: for (int i = 0; i <= bytes.length - MARKER.length; i++) {
            for (int j = 0; j < MARKER.length; j++) {
                if (bytes[i + j] != MARKER[j]) continue outer;
            }
            new ClassReader(bytes).accept(this, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return;
        }
    }

    @Override
    public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
        if (!MOD.equals(descriptor)) return null;
        return new AnnotationVisitor(Opcodes.ASM9) {
            private String id;
            private int sides = CLIENT | SERVER;

            @Override public void visit(String name, Object value) {
                if ("value".equals(name)) id = (String) value;
            }

            @Override public AnnotationVisitor visitArray(String name) {
                if (!"dist".equals(name)) return null;
                sides = 0;
                return this;
            }

            @Override public void visitEnum(String name, String descriptor, String value) {
                if ("CLIENT".equals(value)) sides |= CLIENT;
                if ("DEDICATED_SERVER".equals(value)) sides |= SERVER;
            }

            @Override public void visitEnd() {
                if (id != null) masks.merge(id, sides, (a,b) -> a | b);
            }
        };
    }
}
