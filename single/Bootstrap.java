package sax.bundle;

import java.lang.instrument.Instrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarFile;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

/** Agent entry only. Never expose Bukkit or ASM to the bootstrap loader. */
public final class Bootstrap {
    public static void premain(String mode, Instrumentation inst) throws Exception {
        if (Runtime.version().feature() < 25) throw new IllegalStateException("Private generation requires Java 25 and a compatible 26.3 server.");
        if (mode == null || mode.isBlank()) throw new IllegalArgumentException("Use =portable");
        Path jar = Path.of(Bootstrap.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        try (var source = new JarFile(jar.toFile())) {
            Path core = unpack(source, "SaxKernel.jar");
            Path agent = unpack(source, "SaxGen.jar");
            inst.appendToBootstrapClassLoaderSearch(new JarFile(core.toFile()));
            var isolated = new URLClassLoader(new URL[]{agent.toUri().toURL()},
                    ClassLoader.getPlatformClassLoader());
            Class.forName("sax.gen.Agent", true, isolated)
                    .getMethod("premain", String.class, Instrumentation.class)
                    .invoke(null, mode, inst);
        }
    }

    private static Path unpack(JarFile source, String name) throws Exception {
        byte[] data;
        try (var in = source.getInputStream(source.getJarEntry("components/" + name))) {
            data = in.readAllBytes();
        }
        String id = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        Path dir = Path.of("plugins", "SummerAntiXray", "runtime");
        Files.createDirectories(dir);
        Path file = dir.resolve(id + "-" + name);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            Path temp = Files.createTempFile(dir, "unpack-", ".tmp");
            try {
                Files.write(temp, data);
                Files.move(temp, file);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || Files.size(file) != data.length || !Arrays.equals(data, Files.readAllBytes(file)))
            throw new IllegalStateException("Invalid private generation component: " + name);
        return file;
    }
}
