package sax.gen;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.util.*;

import javax.crypto.*;
import javax.crypto.spec.*;

/** Portable credentials for a single world. Never imports an existing launcher's vault. */
final class WorldKey {
    private static final int MAGIC = 0x53415801, HEADER = 4 + 16 + 16 + 12;
    private static final SecureRandom random = new SecureRandom();

    private static char[] password(boolean pipe, String prompt) throws IOException {
        if (!pipe) {
            Console c = System.console();
            if (c == null || !c.isTerminal()) throw new IOException("请使用交互式终端输入口令");
            return c.readPassword("%s", prompt);
        }
        // Explicit redirected input for isolated automated checks. No command-line secrets.
        if (System.console() != null && System.console().isTerminal())
            throw new IOException("pipe required");
        char[] buffer = new char[128];
        try {
            for (int i = 0; i < buffer.length; i++) {
                int b = System.in.read();
                if (b == '\n') return Arrays.copyOf(buffer, i);
                if (b < 32 || b > 126) throw new IOException("invalid input");
                buffer[i] = (char) b;
            }
            throw new IOException("input too long");
        } finally {
            Arrays.fill(buffer, '\0');
        }
    }

    private static void save(Path file, byte[] bytes) throws IOException {
        // Encrypt before create. Restrict access to this process owner on Windows.
        var acl =
                Files.getFileAttributeView(
                        file.toAbsolutePath().getParent(), AclFileAttributeView.class);
        if (acl != null) {
            var user =
                    file.getFileSystem()
                            .getUserPrincipalLookupService()
                            .lookupPrincipalByName(System.getProperty("user.name"));
            var entry =
                    AclEntry.newBuilder()
                            .setType(AclEntryType.ALLOW)
                            .setPrincipal(user)
                            .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                            .build();
            Files.createFile(
                    file,
                    new FileAttribute<List<AclEntry>>() {
                        public String name() {
                            return "acl:acl";
                        }

                        public List<AclEntry> value() {
                            return List.of(entry);
                        }
                    });
        } else
            Files.createFile(
                    file,
                    PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rw-------")));
        Files.write(file, bytes, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
    }

    // Windows CurrentUser DPAPI wraps only the derived AES key. Never use a console,
    // command-line argument or environment variable to transport secret material.
    private static byte[] dpapi(byte[] bytes, boolean unlock)
            throws IOException, InterruptedException {
        if (!System.getProperty("os.name").startsWith("Windows"))
            throw new IOException("自动解锁仅支持 Windows");
        Path ps =
                Path.of(
                        System.getenv("SystemRoot"),
                        "System32",
                        "WindowsPowerShell",
                        "v1.0",
                        "powershell.exe");
        String code =
                "$ErrorActionPreference='Stop';Add-Type -AssemblyName System.Security;"
                        + "$b=New-Object IO.MemoryStream;[Console]::OpenStandardInput().CopyTo($b);"
                        + "$v=[Security.Cryptography.ProtectedData]::"
                        + (unlock ? "Unprotect" : "Protect")
                        + "($b.ToArray(),$null,[Security.Cryptography.DataProtectionScope]::CurrentUser);"
                        + "[Console]::OpenStandardOutput().Write($v,0,$v.Length)";
        var proc =
                new ProcessBuilder(
                                ps.toString(),
                                "-NoLogo",
                                "-NoProfile",
                                "-NonInteractive",
                                "-Command",
                                code)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
        try {
            try (var in = proc.getOutputStream()) {
                in.write(bytes);
            }
            if (!proc.waitFor(20, java.util.concurrent.TimeUnit.SECONDS) || proc.exitValue() != 0)
                throw new IOException("Windows 解锁失败，请用原用户运行或改回 portable");
            try (var out = proc.getInputStream()) {
                byte[] data = out.readNBytes(4097);
                if (unlock ? data.length != 32 : data.length < 32 || data.length > 4096)
                    throw new IOException("本机解锁数据格式错误");
                return data;
            }
        } finally {
            if (proc.isAlive()) proc.destroyForcibly();
        }
    }

    static void start(String level, String mode) throws Exception {
        if (!level.matches("[a-zA-Z0-9_-]{1,64}")) throw new IOException("请检查 level-name");
        Path plugin = Path.of("plugins/SummerAntiXray.jar");
        Path versioned = Path.of("plugins/SummerAntiXray-" + Kernel.VERSION + ".jar");
        if (Files.isRegularFile(plugin) == Files.isRegularFile(versioned))
            throw new IOException("plugins 中应只有一份 SummerAntiXray.jar");
        try (var jar =
                new java.util.jar.JarFile((Files.exists(plugin) ? plugin : versioned).toFile())) {
            var entry = jar.getJarEntry("plugin.yml");
            if (entry == null
                    || !new String(jar.getInputStream(entry).readAllBytes(), UTF_8)
                            .lines()
                            .anyMatch(("version: " + Kernel.VERSION)::equals))
                throw new IOException("请同步更新插件和生成组件");
        }
        boolean auto = mode.equals("auto"), remember = mode.equals("remember");
        boolean pipe =
                mode.equals("pipe")
                        || remember && (System.console() == null || !System.console().isTerminal());
        Path local = Path.of(level + ".sax-auto");
        Path world = Path.of(level),
                marker = world.resolve(".sax-id"),
                file = Path.of(level + ".sax-key");
        boolean fresh =
                Files.notExists(world, LinkOption.NOFOLLOW_LINKS)
                        && Files.notExists(file, LinkOption.NOFOLLOW_LINKS);
        if ((auto || remember) && fresh) throw new IOException("请先用 portable 创建新世界并完成首次启动");
        if (remember && Files.exists(local, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("已存在自动解锁文件，不会覆盖");
        if (auto
                && (!Files.isRegularFile(local, LinkOption.NOFOLLOW_LINKS)
                        || Files.size(local) > 4096))
            throw new IOException("缺少有效的本机解锁文件，请改用 portable");
        if ((fresh && !Files.notExists(local, LinkOption.NOFOLLOW_LINKS))
                || Files.exists(Path.of(level + ".sax.json"))
                || Files.exists(Path.of("private/generation.dpapi"))
                || (!fresh
                        && (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
                                || Files.isSymbolicLink(world)
                                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                                || Files.size(file) != HEADER + 48)))
            throw new IOException("旧世界或凭据不完整，拒绝创建新密钥");
        byte[] data = fresh ? new byte[HEADER + 48] : Files.readAllBytes(file);
        ByteBuffer in = ByteBuffer.wrap(data);
        if (fresh) {
            random.nextBytes(data);
            in.putInt(0, MAGIC);
        }
        if (in.getInt() != MAGIC) throw new IOException("凭据格式错误");
        UUID id = new UUID(in.getLong(), in.getLong());
        if (!fresh && !id.toString().equals(Files.readString(marker)))
            throw new IOException("世界标记不匹配");
        byte[] salt = new byte[16], iv = new byte[12];
        in.get(salt).get(iv);
        char[] pass = auto ? null : password(pipe, fresh ? "设置新世界口令（至少 16 个字符）: " : "输入世界口令: ");
        if (!auto && pass == null) throw new EOFException();
        byte[] key = new byte[32], derived = null;
        try {
            if (!auto && pass.length < 16) throw new IOException("口令不足 16 个字符");
            if (fresh) {
                char[] verify = password(pipe, "确认世界口令: ");
                try {
                    if (!Arrays.equals(pass, verify)) throw new IOException("两次口令不一致");
                } finally {
                    if (verify != null) Arrays.fill(verify, '\0');
                }
            }
            if (auto) derived = dpapi(Files.readAllBytes(local), true);
            else {
                var spec = new PBEKeySpec(pass, salt, 600000, 256);
                try {
                    derived =
                            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                                    .generateSecret(spec)
                                    .getEncoded();
                } finally {
                    spec.clearPassword();
                }
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    fresh ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,
                    new SecretKeySpec(derived, "AES"),
                    new GCMParameterSpec(128, iv));
            cipher.updateAAD(data, 0, HEADER);
            cipher.updateAAD(level.getBytes(UTF_8));
            if (fresh) {
                random.nextBytes(key);
                cipher.doFinal(key, 0, key.length, data, HEADER);
                Files.createDirectory(world);
                save(file, data);
                Files.writeString(marker, id.toString(), StandardOpenOption.CREATE_NEW);
            } else cipher.doFinal(data, HEADER, 48, key);
            if (remember) save(local, dpapi(derived, false));
            System.setProperty("sax.world", level);
            System.setProperty("sax.hosts", "true");
            System.setProperty("sax.background", "true");
            Kernel.start(key, id);
        } finally {
            if (pass != null) Arrays.fill(pass, '\0');
            Arrays.fill(key, (byte) 0);
            if (derived != null) Arrays.fill(derived, (byte) 0);
        }
    }
}
