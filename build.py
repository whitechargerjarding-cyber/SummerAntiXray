"""Build against a local, initialized Paper-family server directory."""
import argparse
import io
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


def generation(work, jars):
    shutil.copytree(here / "g", work / "g")
    classes = compile_java(work, "g", jars, 25)
    output = work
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


def dependencies(root, version):
    server, = (root / "versions" / version).glob("*.jar")
    with zipfile.ZipFile(server) as jar:
        info = json.loads(jar.read("version.json"))
    if info["id"] != version:
        raise ValueError(f"{server}: expected {version}, found {info['id']}")
    return info["protocol_version"], [server, *sorted(root.glob("libraries/**/*.jar"))]


def networks(work, servers, entry):
    profiles = {}
    for version in servers:
        protocol, jars = dependencies(servers[version], version)
        print(f"{version} / {protocol}", flush=True)
        stage = work / version
        shutil.copytree(here / "v", stage / "v")
        joint = version == "26.3"
        if not joint:
            adapt(stage, version)
        classes = compile_java(stage, "v", [entry, *jars], 21 if version.startswith("1.") else 25)
        files = {p.relative_to(classes).as_posix(): p.read_bytes()
                 for p in sorted(classes.rglob("*.class"))}
        # Only merge patch releases when their compiled adapters actually match.
        tested = "Purpur-2655,Canvas-1014,Paper-249,Folia-6" if joint else f"Paper-{PAPER[version]}"
        if joint and len(servers) == 1:
            tested = "Purpur-2655,Canvas-1014"
        previous, gen, builds = profiles.setdefault(protocol, (files, joint, []))
        if previous != files or gen != joint:
            raise ValueError(f"Incompatible adapters for protocol {protocol}: {version}")
        builds.extend(f"{version}/{core}" for core in tested.split(","))

    for protocol, (files, joint, builds) in sorted(profiles.items()):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as jar:
            jar.writestr("sax-build.properties",
                         f"protocol={protocol}\ngeneration={str(joint).lower()}\ntested={','.join(builds)}\n")
            for name, data in files.items():
                jar.writestr(name, data)
        yield f"network/{protocol}.jar", buf.getvalue()


def universal(servers, output):
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        for folder in ("entry", "single"):
            shutil.copytree(here / folder, work / folder)
        first = "1.20.6" if "1.20.6" in servers else "26.3"
        _, oldest = dependencies(servers[first], first)
        entry = compile_java(work, "entry", oldest, 21)
        agent = compile_java(work, "single", [], 21)
        _, newest = dependencies(servers["26.3"], "26.3")
        generation(work, newest)
        artifact = work / "SummerAntiXray.jar"
        with zipfile.ZipFile(artifact, "w", zipfile.ZIP_DEFLATED) as jar:
            jar.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n"
                         "paperweight-mappings-namespace: mojang\r\n"
                         "Premain-Class: sax.bundle.Bootstrap\r\n\r\n")
            jar.write(here / "NOTICE.txt", "NOTICE.txt")
            for folder in (entry, agent, here / "v/resources"):
                for file in sorted(folder.rglob("*")):
                    if file.is_file():
                        jar.write(file, file.relative_to(folder))
            for name, data in networks(work, servers, entry):
                jar.writestr(name, data, compress_type=zipfile.ZIP_STORED)
            for name in ("SaxGen.jar", "SaxKernel.jar"):
                jar.write(work / name, "components/" + name)
        output.parent.mkdir(parents=True, exist_ok=True)
        with artifact.open("rb") as src, output.open("xb") as dest:
            shutil.copyfileobj(src, dest)
        print(output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("servers", type=Path, help="parent of one initialized server per version")
    parser.add_argument("--lab-26", action="store_true", help="use one initialized 26.3 server directory directly")
    args = parser.parse_args()
    servers = {"26.3": args.servers.resolve()} if args.lab_26 else {
        v: args.servers.resolve() / v for v in [*PAPER, "26.3"]}
    universal(servers, here / "out/SummerAntiXray.jar")
