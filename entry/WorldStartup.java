package town.summer.bootstrap;

import io.papermc.paper.ServerBuildInfo;
import net.minecraft.world.level.storage.LevelResource;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.locks.LockSupport;

/** Check the actual world before selecting a network adapter, even with a damaged bundle. */
final class WorldStartup {
    private WorldStartup() {}

    static boolean generationReady(JavaPlugin owner) throws Exception {
        // 启动参数可以覆盖世界目录，以核心实际打开的路径核对凭据。
        var server = ((CraftServer) owner.getServer()).getServer();
        var dir = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        try {
            var kernel = Class.forName("sax.gen.Kernel", false, null);
            if (!Files.isSameFile(dir, Path.of(System.getProperty("sax.world"))))
                throw new IllegalStateException("实际世界目录与生成凭据不一致，请检查 level-name 和启动脚本。");
            if (!owner.getPluginMeta().getVersion().equals(kernel.getMethod("version").invoke(null)))
                throw new IllegalStateException("生成组件未初始化或版本不匹配。请使用同一版本的插件与生成组件。");
            return true;
        } catch (ClassNotFoundException absent) {
            if (!Files.notExists(dir.resolve(".sax-id"))
                    || !Files.notExists(dir.resolve(".summer-world"))
                    || !Files.notExists(dir.resolveSibling(dir.getFileName() + ".sax-key"))
                    || Boolean.getBoolean("sax.hosts"))
                throw new IllegalStateException("该世界已使用私有生成。请恢复原 Agent 启动参数和匹配的世界凭据。");
            return false;
        }
    }

    // Canvas 关服线程需要插件管理器的锁，必须在 enablePlugin 持锁之前执行。
    static void stop(JavaPlugin owner) {
        var bukkit = owner.getServer();
        String brand = ServerBuildInfo.buildInfo().brandName();
        if (!bukkit.getWorlds().isEmpty() || !("Purpur".equalsIgnoreCase(brand)
                || "Canvas".equalsIgnoreCase(brand) || "Paper".equalsIgnoreCase(brand))) {
            bukkit.shutdown();
            return;
        }
        var server = ((CraftServer) bukkit).getServer();
        // 仅请求 shutdown 仍可能继续准备强加载区块。
        server.close();
        // Purpur 同步关闭。Canvas 另起线程，启动失败时必须阻止它继续进入 loadLevel。
        while (!server.hasFullyShutdown && server.shutdownThread != Thread.currentThread()) {
            var closing = server.shutdownThread;
            if (closing != null && !closing.isAlive()) break;
            LockSupport.parkNanos(10_000_000L);
        }
    }
}
