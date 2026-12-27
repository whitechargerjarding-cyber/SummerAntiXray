package town.summer.bootstrap;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.zip.ZipInputStream;

/** The Bukkit entry point must load on Java 21 without linking newer server classes. */
public final class SummerPlugin extends JavaPlugin {
    public interface Network extends TabExecutor {
        void onLoad(Properties profile, boolean joint);
        void onEnable();
        void onDisable();
    }

    private Network network;

    @Override
    public void onLoad() {
        boolean mustStop = true;
        try {
            boolean joint = WorldStartup.generationReady(this);
            mustStop = joint;
            network = loadNetwork(joint);
        } catch (Exception | LinkageError failure) {
            getLogger().severe("网络保护未加载。" + failure);
            if (mustStop) {
                getLogger().severe("无法安全确认私有生成，停止启动。请核对插件、启动参数与世界凭据。");
                try {
                    WorldStartup.stop(this);
                } catch (RuntimeException | LinkageError stopFailure) {
                    getLogger().severe("核心不支持提前关闭。" + stopFailure);
                    getServer().shutdown();
                }
            }
        }
    }

    @SuppressWarnings("deprecation")
    private Network loadNetwork(boolean joint) throws IOException, ReflectiveOperationException {
        int protocol = getServer().getUnsafe().getProtocolVersion();
        try (var stream = getResource("network/" + protocol + ".jar")) {
            if (stream == null) {
                throw new IOException("没有适用于服务端协议 " + protocol + " 的适配，请检查服务端版本。");
            }
            var loader = new NetworkLoader(getClassLoader());
            var profile = new Properties();
            try (var zip = new ZipInputStream(stream)) {
                for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    String name = entry.getName();
                    if (name.equals("sax-build.properties")) {
                        profile.load(zip);
                    } else if (name.startsWith("town/summer/sax/") && name.endsWith(".class")) {
                        String type = name.substring(0, name.length() - 6).replace('/', '.');
                        loader.classes.put(type, zip.readAllBytes());
                    }
                }
            }
            if (!Integer.toString(protocol).equals(profile.getProperty("protocol"))) {
                throw new IOException("适配信息与协议不匹配，请重新下载完整插件。");
            }
            var adapter = loader.loadClass("town.summer.sax.SummerAntiXray").asSubclass(Network.class)
                    .getConstructor(JavaPlugin.class).newInstance(this);
            adapter.onLoad(profile, joint);
            return adapter;
        }
    }

    @Override
    public void onEnable() {
        if (network == null) {
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        network.onEnable();
    }

    @Override
    public void onDisable() {
        if (network != null) network.onDisable();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        return network != null && network.onCommand(sender, command, label, args);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return network == null ? List.of() : network.onTabComplete(sender, command, alias, args);
    }

    // Keep the server's classes and Bukkit plugin ownership in the parent loader.
    private static final class NetworkLoader extends ClassLoader {
        private final Map<String, byte[]> classes = new HashMap<>();

        NetworkLoader(ClassLoader parent) {
            super(parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith("town.summer.sax.")) return super.loadClass(name, resolve);
            synchronized (getClassLoadingLock(name)) {
                Class<?> type = findLoadedClass(name);
                if (type == null) {
                    byte[] bytes = classes.remove(name);
                    if (bytes == null) throw new ClassNotFoundException(name);
                    type = defineClass(name, bytes, 0, bytes.length);
                }
                if (resolve) resolveClass(type);
                return type;
            }
        }
    }
}
