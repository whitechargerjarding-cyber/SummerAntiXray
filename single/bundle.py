"""Pack the three tested artifacts without modifying their classes."""
from pathlib import Path
import subprocess, tempfile, zipfile, sys

source, output = map(Path, sys.argv[1:])
javac = "javac"
with tempfile.TemporaryDirectory() as work:
    subprocess.run([javac, "-d", work, Path(__file__).with_name("Bootstrap.java")], check=True)
    output.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(source / "SummerAntiXray.jar") as src, zipfile.ZipFile(
            output / "SummerAntiXray.jar", "x", zipfile.ZIP_DEFLATED) as dest:
        dest.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nPremain-Class: sax.bundle.Bootstrap\r\n\r\n")
        for entry in src.namelist():
            if entry != "META-INF/MANIFEST.MF":
                dest.writestr(entry, src.read(entry))
        dest.write(Path(work) / "sax/bundle/Bootstrap.class", "sax/bundle/Bootstrap.class")
        for name in ("SaxGen.jar", "SaxKernel.jar"):
            dest.write(source / name, "components/" + name)
