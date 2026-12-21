"""Offline tests for the actual layout source. Only the Bukkit protocol supplier is stubbed."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile

engine = Path(__file__).resolve().parents[1]
server = Path(sys.argv[1])
jars = [*server.glob("versions/*/*.jar"), *server.glob("libraries/**/*.jar")]
source = engine / "v/town/summer/sax"
with tempfile.TemporaryDirectory() as tmp:
    work = Path(tmp)
    stub = work / "Bukkit.java"
    stub.write_text("""package org.bukkit;
public final class Bukkit {
    public static Bukkit getUnsafe() { return new Bukkit(); }
    public int getProtocolVersion() { return Integer.getInteger("test.protocol"); }
}
""")
    # Compile ChunkLayout in isolation against the actual Column and VarInt codec.
    cp = os.pathsep.join(map(str, [work, Path(sys.argv[2]), *jars]))
    args = work / "args.txt"
    args.write_text('-cp "' + cp.replace(chr(92), '/') + '"', encoding="utf8")
    subprocess.run(["javac", "-J-Dfile.encoding=UTF-8", "-proc:none",
                    "-d", work, "@" + str(args), stub, source / "ChunkLayout.java",
                    engine / "tests/LayoutCheck.java"], check=True)
    for protocol in (766, 769, 770, 774, 775, 777):
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-ea",
                        f"-Dtest.protocol={protocol}", "@" + str(args),
                        "town.summer.sax.LayoutCheck"], check=True)
