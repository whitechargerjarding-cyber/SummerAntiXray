package town.summer.sax;

import org.bukkit.command.*;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.*;

/**
 * Only the local operator can explicitly approve a trusted, standalone policy artifact. No
 * untrusted download, directory watcher, plugin reload or connection replacement.
 */
final class Rules {
    private static final String NAME = "town.summer.sax.RayKernel";
    private static final String ENTRY = NAME.replace('.', '/') + ".class";
    private final Sight.Rule builtin = new RayKernel();
    private final AtomicBoolean busy = new AtomicBoolean();
    private final SummerAntiXray plugin;
    private volatile Sight.Rule active = builtin;
    private volatile String label = "内置";

    Rules(SummerAntiXray plugin) {
        this.plugin = plugin;
    }

    Sight.Rule current() {
        return active;
    }

    String label() {
        return label;
    }

    void update(CommandSender sender, String[] args) {
        if (sender != plugin.owner.getServer().getConsoleSender()
                || !(sender instanceof ConsoleCommandSender)
                || sender instanceof RemoteConsoleCommandSender) {
            sender.sendMessage("只能在本机服务端控制台操作。");
            return;
        }
        if (args.length != 2 || !(args[1].equals("reset") || args[1].matches("[0-9a-fA-F]{64}"))) {
            sender.sendMessage("sax update <可信射线补丁的 SHA-256 或 reset>");
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            sender.sendMessage("正在检查射线补丁。");
            return;
        }
        String digest = args[1];
        plugin.owner.getServer()
                .getAsyncScheduler()
                .runNow(
                        plugin.owner,
                        task -> {
                            try {
                                Sight.Rule next = digest.equals("reset") ? builtin : load(digest);
                                if (plugin.owner.isEnabled()) {
                                    activate(
                                            next, next == builtin ? "内置" : digest.substring(0, 12));
                                    plugin.owner.getLogger()
                                            .info("SAX_UPDATE 已切换射线计算 " + label + "，重启恢复内置版本。");
                                }
                            } catch (Exception | LinkageError problem) {
                                plugin.owner.getLogger()
                                        .warning(
                                                "SAX_UPDATE 拒绝补丁，保留原计算模块。请核对 sight.jar、摘要与版本。"
                                                        + problem.getClass().getSimpleName());
                            } finally {
                                busy.set(false);
                            }
                        });
    }

    private synchronized void activate(Sight.Rule next, String name) {
        label = name;
        active = next;
        for (View v : plugin.sessions.values()) v.rulesChanged();
    }

    synchronized void failed(Sight.Rule broken) {
        if (broken == builtin || active != broken) return;
        activate(builtin, "内置");
        plugin.owner.getLogger().warning("SAX_UPDATE 射线补丁执行异常，已恢复内置版本。");
    }

    private Sight.Rule load(String expected) throws Exception {
        Path file = plugin.owner.getDataFolder().toPath().resolve("sight.jar");
        byte[] bytes;
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(65537);
        }
        if (bytes.length > 65536
                || !MessageDigest.isEqual(
                        HexFormat.of().parseHex(expected),
                        MessageDigest.getInstance("SHA-256").digest(bytes)))
            throw new IOException();
        try (var zip = new JarInputStream(new ByteArrayInputStream(bytes))) {
            if (zip.getManifest() == null
                    || !"3.1.0"
                            .equals(
                                    zip.getManifest()
                                            .getMainAttributes()
                                            .getValue("SAX-Sight-ABI"))) throw new IOException();
            var entry = zip.getNextJarEntry();
            if (entry == null || !entry.getName().equals(ENTRY)) throw new IOException();
            byte[] code = zip.readNBytes(65537);
            if (code.length > 65536 || zip.getNextJarEntry() != null) throw new IOException();
            class PolicyLoader extends ClassLoader {
                PolicyLoader() {
                    super(Sight.class.getClassLoader());
                }

                Class<?> policy(byte[] b) {
                    return defineClass(NAME, b, 0, b.length);
                }
            }
            return new PolicyLoader()
                    .policy(code)
                    .asSubclass(Sight.Rule.class)
                    .getConstructor()
                    .newInstance();
        }
    }
}
