"""Build against a local, initialized Paper-family server directory."""
import argparse
import sys
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

here = Path(__file__).resolve().parent

# Only NMS interface differences need patches. Column framing lives in ChunkLayout.
BASE = ("legacy-packets",)
FIELDS = BASE + ("chunk-fields",)
LOCATION = FIELDS + ("resource-location",)
PACKED = LOCATION + ("piston-nbt",)
FLAGS = PACKED + ("particle-flags",)
HEIGHT = FLAGS + ("build-height",)
PROFILES = {
    "26.2": BASE + ("piston-registry",),
    "26.1.2": BASE,
    "26.1.1": BASE,
    "1.21.11": FIELDS,
    **{f"1.21.{i}": LOCATION for i in range(6, 11)},
    "1.21.5": LOCATION,
    "1.21.4": PACKED,
    "1.21.3": FLAGS,
    "1.21.1": HEIGHT,
    "1.21": HEIGHT,
    "1.20.6": HEIGHT + ("sent-chunks",),
}


PAPER = {
    "1.20.6": 151,
    "1.21": 130,
    "1.21.1": 133,
    "1.21.10": 130,
    "1.21.11": 133,
    "1.21.3": 83,
    "1.21.4": 232,
    "1.21.5": 114,
    "1.21.6": 48,
    "1.21.7": 32,
    "1.21.8": 60,
    "1.21.9": 59,
    "26.1.1": 29,
    "26.1.2": 74,
    "26.2": 135
}


def adapt(work, version):
    source = work / "v/town/summer/sax"
    # Keep patch paths relative to this staged package, even inside a Git checkout.
    env = dict(os.environ, GIT_CEILING_DIRECTORIES=str(source.parent))
    for name in PROFILES[version]:
        patch = here / "adapters" / (name + ".patch")
        subprocess.run(["git", "apply", "--no-index", "--whitespace=error", str(patch)],
                       cwd=source, env=env, check=True)

    manifest = work / "v/resources/plugin.yml"
    fields = {
        "api-version": f"'{version}'",
        "description": f"基于通视判断的矿石网络隐藏（{version} 网络版）",
    }
    lines = manifest.read_text(encoding="utf8").splitlines()
    for i, line in enumerate(lines):
        key = line.partition(":")[0]
        if key in fields:
            lines[i] = f"{key}: {fields.pop(key)}"
    if fields:
        raise ValueError(f"Missing plugin.yml fields: {list(fields)}")
    manifest.write_text("\n".join(lines) + "\n", encoding="utf8")

def compile_java(work, module, jars, release):
    classes = work / "classes" / module
    classes.mkdir(parents=True)
    sources = sorted((work / module).rglob("*.java"))
    args = ["-encoding", "UTF-8", "-proc:none", "--release", str(release),
            "-d", classes, "-cp", os.pathsep.join(map(str, jars)), *sources]
    argfile = work / "javac.args"
    argfile.write_text("\n".join('"' + str(x).replace(chr(92), "/") + '"' for x in args),
                       encoding="utf8")
    subprocess.run(["javac", "-J-Dfile.encoding=UTF-8", "@" + str(argfile)], check=True)
    return classes


def package(work, output, jars, release, joint):
    classes = compile_java(work, "v", jars, release)
    with zipfile.ZipFile(output / "SummerAntiXray.jar", "w", zipfile.ZIP_DEFLATED) as jar:
        for folder in (classes, work / "v/resources"):
            for file in sorted(folder.rglob("*")):
                if file.is_file():
                    jar.write(file, file.relative_to(folder))
    if not joint:
        return

    shutil.copytree(here / "g", work / "g")
    classes = compile_java(work, "g", jars, release)
    with (zipfile.ZipFile(output / "SaxGen.jar", "w", zipfile.ZIP_DEFLATED) as agent,
          zipfile.ZipFile(output / "SaxKernel.jar", "w") as kernel):
        agent.writestr("META-INF/MANIFEST.MF",
                       "Manifest-Version: 1.0\r\nBoot-Class-Path: SaxKernel.jar\r\n"
                       "Premain-Class: sax.gen.Agent\r\n\r\n")
        for file in sorted(classes.rglob("*.class")):
            dest = kernel if file.name.startswith("Kernel") else agent
            dest.write(file, file.relative_to(classes))
        for name in ("asm-9.9.1.jar", "asm-tree-9.9.1.jar"):
            dep, = [j for j in jars if j.name == name]
            with zipfile.ZipFile(dep) as src:
                for item in src.namelist():
                    if item.startswith("org/") and item.endswith(".class"):
                        agent.writestr(item, src.read(item))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("server", type=Path)
    parser.add_argument("version", choices=["26.3", *PROFILES])
    args = parser.parse_args()
    version = args.version
    server, = (args.server / "versions" / version).glob("*.jar")
    with zipfile.ZipFile(server) as jar:
        protocol = json.loads(jar.read("version.json"))["protocol_version"]
    joint = version == "26.3"
    tested = "Purpur-2655,Canvas-1014,Paper-249,Folia-6" if joint else "Paper-" + str(PAPER[version])
    output = here / "out" / version
    if output.exists():
        parser.error(f"Output already exists: {output}")
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        shutil.copytree(here / "v", work / "v")
        if not joint:
            adapt(work, version)
        (work / "v/resources/sax-build.properties").write_text(
            f"protocol={protocol}\ngeneration={str(joint).lower()}\ntested={tested}\n",
            encoding="ascii")
        artifacts = work / "artifacts"
        artifacts.mkdir()
        package(work, artifacts, [server, *args.server.glob("libraries/**/*.jar")],
                21 if version.startswith("1.") else 25, joint)
        if joint:
            bundle = work / "bundle"
            subprocess.run([sys.executable, here / "single/bundle.py", artifacts, bundle], check=True)
            artifacts = bundle
        shutil.copytree(artifacts, output)
        print(output)


if __name__ == "__main__":
    main()
