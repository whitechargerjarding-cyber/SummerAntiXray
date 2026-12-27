package town.summer.sax;

import io.papermc.paper.ServerBuildInfo;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import org.bukkit.Server;

import java.util.Properties;

/** 线格式由构建时的协议决定，实测核心列表只用于状态提示。 */
record Compatibility(int protocol, boolean generation, String testedCores) {
    // 旧核心在这里使用 location()。所有缓存和发包路径必须用同一种维度 ID。
    static String dimensionId(ResourceKey<Level> key) {
        return key.identifier().toString();
    }

    static Compatibility read(Properties p) {
        return new Compatibility(
                Integer.parseInt(p.getProperty("protocol")),
                Boolean.parseBoolean(p.getProperty("generation")),
                p.getProperty("tested", ""));
    }

    boolean tested(ServerBuildInfo info) {
        String core = info.minecraftVersionId() + "/" + info.brandName() + "-" + info.buildNumber().orElse(-1);
        for (String entry : testedCores.split(",")) {
            if (entry.equalsIgnoreCase(core)) return true;
        }
        return false;
    }

    @SuppressWarnings("deprecation")
    void checkNetwork(Server server) {
        int actual = server.getUnsafe().getProtocolVersion();
        if (actual != protocol) {
            throw new IllegalStateException(
                    "区块协议不匹配，需要 " + protocol + "，实际 " + actual + "。请更新插件并检查服务端版本。");
        }
    }

    // The agent independently checks the bytecode of every generation hook before use.
    void checkGeneration(Server server) {
        checkNetwork(server);
        String brand = ServerBuildInfo.buildInfo().brandName();
        if (!generation || !("Purpur".equalsIgnoreCase(brand) || "Canvas".equalsIgnoreCase(brand)))
            throw new IllegalStateException("联合模式需要兼容的 26.3 Purpur 或 Canvas。");
    }
}
