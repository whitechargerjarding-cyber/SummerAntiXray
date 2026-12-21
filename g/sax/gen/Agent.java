package sax.gen;

import static org.objectweb.asm.Opcodes.*;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import java.io.*;
import java.lang.instrument.*;
import java.lang.reflect.*;
import java.nio.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;

import javax.crypto.*;

/** In-memory patch, no on-disk server changes. */
public final class Agent implements ClassFileTransformer {
    static final String TARGET = "net/minecraft/world/level/chunk/ChunkGenerator";
    static final Set<String> EXPECTED =
            Set.of(
                    "2dc3eaf5f7a68db10cb0f9886c1de493933bf7c5209c03f687e07924435b1750",
                    "775d9265a0869f9692cbede5670d8c93c845f150dcd7a29381c857d98acba546");
    static final String FEATURE = "net/minecraft/world/level/levelgen/feature/";
    static final String CHUNK = "net/minecraft/world/level/chunk/";
    static final Map<String, Set<String>> WRITES =
            Map.of(
                    FEATURE + "VegetationPatchFeature",
                            Set.of(
                                    "f5692438106d0f372220a6c604afea443acbe9a5ab1bd1faac6237c018373bbe"),
                    FEATURE + "OreFeature",
                            Set.of(
                                    "2bbc60d8964d9bcdd1db9f192357e14060c683af6bff369ec018b62ff1a2ed30"),
                    FEATURE + "ScatteredOreFeature",
                            Set.of(
                                    "1ca91ebb543336d3e9447a1ac2d2dff056b3ecfeefd17645b39cfec1cd61c635"),
                    CHUNK + "ProtoChunk",
                            Set.of(
                                    "bb6f4a6eb2b1c0044f588e45b9745f86132be9d77d57c850261bf3cd89ac86b3",
                                    "0d013976e92beb4d2bb0523dcccb3a67c91d81abf287ece8729e411022d97e1c"),
                    CHUNK + "LevelChunk",
                            Set.of(
                                    "1210c36f43d3dbcd9e3301cfc30cdd9ca3c69cde2727be2679e939ef25b92be0",
                                    "ef183bc2f8f5f1bdeeaff1c4b596e38a30036d6e5d5b4e84110f841efb347395"));

    static AbstractInsnNode firstCode(AbstractInsnNode n) {
        while (n.getOpcode() < 0) n = n.getNext();
        return n;
    }

    static MethodInsnNode hook(String name, String desc) {
        return new MethodInsnNode(INVOKESTATIC, "sax/gen/Kernel", name, desc, false);
    }

    static byte[] writes(String name, String digest, byte[] input) {
        if (!WRITES.get(name).contains(digest))
            throw new IllegalStateException("unverified " + name);
        ClassNode node = new ClassNode();
        new ClassReader(input).accept(node, 0);
        boolean bulk = name.endsWith("/OreFeature"), feature = name.startsWith(FEATURE);
        boolean patch = name.endsWith("/VegetationPatchFeature");
        int stores = 0, rules = 0;
        for (MethodNode m : node.methods) {
            for (AbstractInsnNode ins : m.instructions.toArray()) {
                if (!(ins instanceof MethodInsnNode call)) continue;
                if (patch && m.name.equals("placeGround") && call.name.equals("test")) {
                    InsnList h = new InsnList();
                    h.add(new InsnNode(DUP));
                    for (int slot : new int[] {8, 1, 4, 7, 0}) h.add(new VarInsnNode(ALOAD, slot));
                    h.add(
                            new FieldInsnNode(
                                    GETFIELD,
                                    name,
                                    "replaceable",
                                    "Lnet/minecraft/core/HolderSet;"));
                    h.add(new VarInsnNode(ILOAD, 6));
                    h.add(new VarInsnNode(ALOAD, 0));
                    h.add(
                            new TypeInsnNode(
                                    INSTANCEOF, FEATURE + "WaterloggedVegetationPatchFeature"));
                    h.add(
                            hook(
                                    "ground",
                                    "(ZLjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;IZ)V"));
                    m.instructions.insert(call, h);
                    rules++;
                }
                if (feature && call.name.equals("canPlaceOre")) {
                    InsnList h = new InsnList();
                    if (bulk) {
                        h.add(new InsnNode(DUP));
                        for (int slot : new int[] {54, 1, 22, 56, 0})
                            h.add(new VarInsnNode(ALOAD, slot));
                        h.add(
                                hook(
                                        "background",
                                        "(ZLjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V"));
                    }
                    m.instructions.insert(call, h);
                    rules++;
                }
                if (!call.owner.equals(CHUNK + "LevelChunkSection")
                        || !call.name.equals("setBlockState")) continue;
                if (!(bulk && m.name.equals("doPlace")
                        || !feature && m.name.equals("setBlockState"))) continue;
                // Consume a duplicate of the actual previous state returned by the successful
                // store.
                InsnList h = new InsnList();
                h.add(new InsnNode(DUP));
                h.add(new VarInsnNode(ALOAD, bulk ? 1 : 0));
                h.add(new VarInsnNode(ALOAD, bulk ? 22 : 1));
                h.add(new VarInsnNode(ALOAD, bulk ? 56 : 2));
                if (bulk)
                    h.add(
                            new MethodInsnNode(
                                    INVOKEVIRTUAL,
                                    FEATURE + "BlockReplacement",
                                    "state",
                                    "()Lnet/minecraft/world/level/block/state/BlockState;",
                                    false));
                h.add(
                        hook(
                                "written",
                                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V"));
                m.instructions.insert(call, h);
                stores++;
            }
        }
        if (stores != (feature && !bulk ? 0 : 1) || rules != (feature ? 1 : 0))
            throw new IllegalStateException("unexpected hooks " + name);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    public static void premain(String args, Instrumentation inst) throws Exception {
        var props = new Properties();
        try (var s = Files.newInputStream(Path.of("server.properties"))) {
            props.load(s);
        }
        if (args != null) {
            try {
                if (Runtime.version().feature() != 25) throw new IOException("需要 Java 25");
                if (!Set.of("portable", "pipe", "remember", "auto").contains(args))
                    throw new IOException("未知 Agent 模式");
                WorldKey.start(props.getProperty("level-name", "world"), args);
                inst.addTransformer(new Agent());
            } catch (Exception | LinkageError failed) {
                String reason =
                        failed instanceof javax.crypto.AEADBadTagException
                                ? "口令或世界凭据不匹配"
                                : failed instanceof IOException
                                        ? failed.getMessage()
                                        : failed.getClass().getSimpleName();
                System.err.println(
                        "SAX_KEY_STOP " + reason + "。已停止，请核对启动参数及该世界的 .sax-id 和 .sax-key 备份。");
                System.exit(2);
            }
            return;
        }
        // Raw key input belongs exclusively to the loopback-only Windows demo.
        if (!"127.0.0.1".equals(props.getProperty("server-ip"))
                || !props.getProperty("level-name").equals(System.getProperty("sax.world")))
            throw new IllegalStateException("常规安装请使用 -javaagent:SaxGen.jar=portable");
        UUID id = UUID.fromString(System.getProperty("sax.id"));
        byte[] key = System.in.readNBytes(32);
        if (key.length != 32) throw new IllegalStateException("world key absent");
        Kernel.start(key, id);
        Arrays.fill(key, (byte) 0);
        inst.addTransformer(new Agent());
    }

    public byte[] transform(
            ClassLoader loader, String name, Class<?> prior, ProtectionDomain pd, byte[] bytecode) {
        if (name == null || (!TARGET.equals(name) && !WRITES.containsKey(name))) return null;
        try {
            String digest =
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytecode));
            if (!TARGET.equals(name)) return writes(name, digest, bytecode);
            if (!EXPECTED.contains(digest))
                throw new IllegalArgumentException("unverified ChunkGenerator " + digest);
            ClassNode node = new ClassNode();
            new ClassReader(bytecode).accept(node, 0);
            int n = 0;
            for (MethodNode m : node.methods)
                if (m.name.equals("addVanillaDecorations")) {
                    for (AbstractInsnNode ins : m.instructions.toArray()) {
                        if (!(ins instanceof MethodInsnNode call)
                                || !call.name.equals("placeWithBiomeCheck")
                                || !call.owner.equals(
                                        "net/minecraft/world/level/levelgen/placement/FeaturePlacer"))
                            continue;
                        if (!(ins.getPrevious() instanceof VarInsnNode origin)
                                || origin.var != 6
                                || !(origin.getPrevious() instanceof VarInsnNode rng)
                                || rng.var != 10
                                || !(rng.getPrevious() instanceof VarInsnNode feat)
                                || feat.var != 26)
                            throw new IllegalStateException("unexpected NMS stack");
                        // Replace only the RandomSource already on stack. Do not mutate the
                        // enclosing RNG.
                        InsnList b = new InsnList();
                        b.add(new VarInsnNode(ALOAD, 26));
                        b.add(new VarInsnNode(ALOAD, 27)); // original registry-name supplier
                        b.add(new VarInsnNode(ALOAD, 1));
                        b.add(
                                new MethodInsnNode(
                                        INVOKEINTERFACE,
                                        "net/minecraft/world/level/WorldGenLevel",
                                        "getLevel",
                                        "()Lnet/minecraft/server/level/ServerLevel;",
                                        true));
                        for (String getter : List.of("getX", "getZ")) {
                            b.add(new VarInsnNode(ALOAD, 6));
                            b.add(
                                    new MethodInsnNode(
                                            INVOKEVIRTUAL,
                                            "net/minecraft/core/BlockPos",
                                            getter,
                                            "()I",
                                            false));
                        }
                        b.add(
                                new MethodInsnNode(
                                        INVOKESTATIC,
                                        "sax/gen/Kernel",
                                        "select",
                                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/util/function/Supplier;Ljava/lang/Object;II)Ljava/lang/Object;",
                                        false));
                        b.add(new TypeInsnNode(CHECKCAST, "net/minecraft/util/RandomSource"));
                        m.instructions.insertBefore(origin, b);
                        m.instructions.insert(call, hook("leave", "()V"));
                        for (var handler : m.tryCatchBlocks)
                            m.instructions.insertBefore(
                                    firstCode(handler.handler), hook("leave", "()V"));
                        n++;
                    }
                }
            if (n != 1) throw new IllegalStateException("hook count " + n);
            ClassWriter output = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            node.accept(output);
            Kernel.markArmed();
            System.out.println("SAX_GEN_ARMED " + digest.substring(0, 12));
            return output.toByteArray();
        } catch (Throwable t) {
            System.err.println("SAX_GEN_REJECTED 生成接口不匹配，已阻止加载。" + name + " " + t);
            return new byte[] {
                0
            }; // force a ClassFormatError instead of silently using the original
        }
    }
}
