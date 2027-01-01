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
    private static volatile boolean installed;
    private static Instrumentation instrumentationHandle;
    private static boolean spearsInstalled;

    public static synchronized void installSpears(String game, String product, ClassLoader server) throws Exception {
        if (!installed || !game.equals(version) || !product.equals(RecoveryAgent.class.getPackage().getImplementationVersion()))
            throw new IllegalStateException("Incompatible embedded agent");
        if (!spearsInstalled) {
            var transformer = new SpearTransformer(game);
            transformer.install(instrumentationHandle,server);
            spearsInstalled = true;
        }
    }

    public static void premain(String args, Instrumentation instrumentation) throws Exception {
        install(instrumentation, false);
    }

    public static void agentmain(String args, Instrumentation instrumentation) throws Exception {
        install(instrumentation, true);
    }

    private static synchronized void install(Instrumentation instrumentation, boolean dynamic) throws Exception {
        if (installed) return;
        if (dynamic && !instrumentation.isRetransformClassesSupported())
            throw new UnsupportedOperationException("Class retransformation unavailable");
        var location = RecoveryAgent.class.getProtectionDomain().getCodeSource().getLocation();
        try (JarFile jar = new JarFile(new java.io.File(location.toURI()))) {
            version = jar.getManifest().getMainAttributes().getValue("Minecraft-Version");
        }
        // Paperclip isolates the game from the system loader. Export only the JDK-only hooks.
        var file = java.nio.file.Files.createTempFile("mhu-journal-", ".jar");
        file.toFile().deleteOnExit();
        try (var out = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(file))) {
            for (String hook : List.of(OWNER,SpearTransformer.HOOK)) {
                try (var bytes = RecoveryAgent.class.getResourceAsStream("/" + hook + ".class")) {
                    out.putNextEntry(new java.util.jar.JarEntry(hook + ".class"));
                    Objects.requireNonNull(bytes).transferTo(out);
                }
            }
        }
        instrumentation.appendToBootstrapClassLoaderSearch(new JarFile(file.toFile()));
        var transformer = new RecoveryAgent();
        instrumentation.addTransformer(transformer, dynamic);
        try {
            if (dynamic) {
                var loaded = new ArrayList<Class<?>>();
                for (Class<?> candidate : instrumentation.getAllLoadedClasses()) {
                    String name = candidate.getName().replace('.', '/');
                    if (!LEVEL.equals(name) && !IO.equals(name)) continue;
                    if (!instrumentation.isModifiableClass(candidate))
                        throw new UnmodifiableClassException(candidate.getName());
                    loaded.add(candidate);
                }
                if (!loaded.isEmpty()) instrumentation.retransformClasses(loaded.toArray(Class<?>[]::new));
            }
            instrumentationHandle = instrumentation;
            installed = true;
        } finally {
            if (!installed) instrumentation.removeTransformer(transformer);
        }
    }

    public static boolean compatible(String game, String product) {
        return installed && game.equals(version) && product.equals(RecoveryAgent.class.getPackage().getImplementationVersion())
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
