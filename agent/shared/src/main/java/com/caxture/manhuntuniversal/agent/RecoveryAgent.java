package com.caxture.manhuntuniversal.agent;

import org.objectweb.asm.*;
import java.lang.instrument.*;
import java.security.ProtectionDomain;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarFile;

/** The server and Bukkit use different class loaders. Only JDK types cross this boundary. */
public final class RecoveryAgent implements ClassFileTransformer {
    private static final String LEVEL = "net/minecraft/world/level/chunk/LevelChunk";
    private static final String IO = "ca/spottedleaf/moonrise/patches/chunk_system/io/MoonriseRegionFileIO";
    private static final String OWNER = "com/caxture/manhuntuniversal/agent/Journal";
    private static final Set<String> bound = ConcurrentHashMap.newKeySet();
    private static String version;

    public static void premain(String args, Instrumentation instrumentation) throws Exception {
        var location = RecoveryAgent.class.getProtectionDomain().getCodeSource().getLocation();
        try (JarFile jar = new JarFile(new java.io.File(location.toURI()))) {
            version = jar.getManifest().getMainAttributes().getValue("Minecraft-Version");
        }
        // Paperclip isolates the game from the system loader. Export only the small JDK-only hook.
        var file = java.nio.file.Files.createTempFile("mhu-journal-", ".jar");
        file.toFile().deleteOnExit();
        try (var out = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(file));
             var bytes = RecoveryAgent.class.getResourceAsStream("/" + OWNER + ".class")) {
            out.putNextEntry(new java.util.jar.JarEntry(OWNER + ".class"));
            Objects.requireNonNull(bytes).transferTo(out);
        }
        instrumentation.appendToBootstrapClassLoaderSearch(new JarFile(file.toFile()));
        instrumentation.addTransformer(new RecoveryAgent());
    }

    public static boolean compatible(String game, String product) {
        return game.equals(version) && product.equals(RecoveryAgent.class.getPackage().getImplementationVersion())
                && bound.containsAll(Set.of(LEVEL, IO)) && !bound.contains("failed");
    }

    @Override public byte[] transform(ClassLoader loader, String name, Class<?> type,
                                      ProtectionDomain domain, byte[] bytes) {
        if (!LEVEL.equals(name) && !IO.equals(name)) return null;
        try {
            if (Class.forName(OWNER.replace('/', '.'), false, loader) != Journal.class) return null;
            ClassReader reader = new ClassReader(bytes);
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override public MethodVisitor visitMethod(int flags, String method, String desc,
                                                           String signature, String[] exceptions) {
                    MethodVisitor target = super.visitMethod(flags, method, desc, signature, exceptions);
                    boolean level = LEVEL.equals(name);
                    if (level ? !method.equals("markUnsaved") || !desc.equals("()V")
                            : !method.equals("scheduleSave") || (flags & Opcodes.ACC_PRIVATE) == 0
                            || !desc.startsWith("(Lnet/minecraft/server/level/ServerLevel;II")) return target;
                    bound.add(name);
                    return new MethodVisitor(Opcodes.ASM9, target) {
                        @Override public void visitCode() {
                            super.visitCode();
                            visitVarInsn(Opcodes.ALOAD, 0);
                            if (!level) {
                                visitVarInsn(Opcodes.ILOAD, 1);
                                visitVarInsn(Opcodes.ILOAD, 2);
                            }
                            visitMethodInsn(Opcodes.INVOKESTATIC, OWNER, level ? "changed" : "writing",
                                    level ? "(Ljava/lang/Object;)V" : "(Ljava/lang/Object;II)V", false);
                        }
                    };
                }
            }, 0);
            return writer.toByteArray();
        } catch (RuntimeException | ReflectiveOperationException | LinkageError failure) {
            bound.add("failed");
            System.err.println("[ManhuntUniversal] Recovery probe unavailable: " + failure);
            return null;
        }
    }
}
