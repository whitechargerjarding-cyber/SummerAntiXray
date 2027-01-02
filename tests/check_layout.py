"""Test the compiled layout in each shipped adapter. Only the Bukkit protocol supplier is stubbed."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile

engine = Path(__file__).resolve().parents[1]
server = Path(sys.argv[1])
jars = [*server.glob("versions/*/*.jar"), *server.glob("libraries/**/*.jar")]
bundle = Path(sys.argv[2])


def check_classes(jar, major):
    for path in jar.namelist():
        if path.endswith(".class"):
            header = jar.read(path)[:8]
            assert header[:4] == bytes.fromhex("cafebabe") and int.from_bytes(header[6:8], "big") == major, path


with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(bundle) as outer:
    work = Path(tmp)
    check_classes(outer, 65)
    assert "town/summer/bootstrap/SummerPlugin.class" in outer.namelist()
    assert "main: town.summer.bootstrap.SummerPlugin" in outer.read("plugin.yml").decode()
    assert "Premain-Class: sax.bundle.Bootstrap" in outer.read("META-INF/MANIFEST.MF").decode()
    for name in ("components/SaxGen.jar", "components/SaxKernel.jar", "NOTICE.txt",
                 "config.yml", "sax/bundle/Bootstrap.class"):
        assert outer.getinfo(name).file_size > 0

    # Keep the compiled server-facing method descriptors when supplying the test protocol.
    stub = work / "Bukkit.java"
    stub.write_text("""package org.bukkit;
public final class Bukkit {
    public static UnsafeValues getUnsafe() { return () -> Integer.getInteger("test.protocol"); }
}
""")
    api = work / "UnsafeValues.java"
    api.write_text("package org.bukkit; public interface UnsafeValues { int getProtocolVersion(); }")
    network = work / "network.jar"
    cp = os.pathsep.join(map(str, [work, network, *jars]))
    args = work / "args.txt"
    args.write_text('-cp "' + cp.replace(chr(92), '/') + '"', encoding="utf8")
    protocols = (777,) if sys.argv[3:] == ["--lab-26"] else range(766, 778)
    for protocol in protocols:
        network.write_bytes(outer.read(f"network/{protocol}.jar"))
        with zipfile.ZipFile(network) as inner:
            check_classes(inner, 65 if protocol < 775 else 69)
            for name in ("SummerAntiXray", "Column", "ChunkLayout", "Projection"):
                assert f"town/summer/sax/{name}.class" in inner.namelist()
            profile = dict(line.split("=", 1) for line in
                           inner.read("sax-build.properties").decode("ascii").splitlines())
            assert int(profile["protocol"]) == protocol
            assert profile["generation"] == ("true" if protocol == 777 else "false")
        if protocol == protocols[0]:
            subprocess.run(["javac", "-J-Dfile.encoding=UTF-8", "-proc:none", "-d", work,
                            "@" + str(args), stub, api, engine / "tests/LayoutCheck.java"], check=True)
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-ea",
                        f"-Dtest.protocol={protocol}", "-cp", cp,
                        "town.summer.sax.LayoutCheck"], check=True)
