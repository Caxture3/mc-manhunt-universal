package com.caxture.manhuntuniversal.recovery;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;

/** Also the plugin JAR's optional -javaagent entry point. Must not link Paper classes. */
public final class EmbeddedAgent {
    private static final String ENTRY = "META-INF/mhu/recovery-agent.jar";
    private static final String AGENT = "com.caxture.manhuntuniversal.agent.RecoveryAgent";

    private static volatile boolean attaching;

    private EmbeddedAgent() {}

    public static void premain(String args, Instrumentation instrumentation) {
        try {
            var jar = new JarFile(extract().toFile());
            instrumentation.appendToSystemClassLoaderSearch(jar);
            Class.forName(AGENT, true, ClassLoader.getSystemClassLoader())
                    .getMethod("premain", String.class, Instrumentation.class).invoke(null, args, instrumentation);
        } catch (Exception | LinkageError failure) {
            System.err.println("[ManhuntUniversal] Recovery Agent startup failed: " + failure);
        }
    }

    static boolean present() {
        // The agent class is visible before agentmain has finished binding both recovery hooks.
        return !attaching && loaded();
    }

    private static boolean loaded() {
        try {
            Class.forName(AGENT, false, ClassLoader.getSystemClassLoader());
            return true;
        } catch (ClassNotFoundException absent) {
            return false;
        }
    }

    private static Path extract() throws Exception {
        // Read our own archive, never a resource supplied by another plugin.
        var location = EmbeddedAgent.class.getProtectionDomain().getCodeSource().getLocation();
        try (var plugin = new JarFile(Path.of(location.toURI()).toFile())) {
            var entry = plugin.getJarEntry(ENTRY);
            if (entry == null) throw new IOException("Missing embedded recovery agent");
            var file = Files.createTempFile("mhu-recovery-", ".jar");
            file.toFile().deleteOnExit();
            try (var input = plugin.getInputStream(entry); var output = Files.newOutputStream(file)) {
                input.transferTo(output);
            }
            return file;
        }
    }

    /** Serialize the two optional users on their workers. Never block a server tick on attachment. */
    static synchronized void attach() throws Exception {
        if (loaded()) return;
        attaching = true;
        try { loadAgent(); }
        finally { attaching = false; }
    }

    private static void loadAgent() throws Exception {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path java = bin.resolve(System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        var child = new ProcessBuilder(java.toString(), "--add-modules", "jdk.attach", "-jar",
                extract().toString(), Long.toString(ProcessHandle.current().pid()))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            if (!child.waitFor(10, TimeUnit.SECONDS)) throw new IOException("Recovery Agent attach timed out");
            if (child.exitValue() != 0 || !loaded()) throw new IOException("Recovery Agent attach failed");
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }
}
