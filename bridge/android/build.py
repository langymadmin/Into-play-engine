"""The Android test app, without Gradle: python bridge/android/build.py

Needs Google's platform 35 and build-tools 35 (unpacked in ../android-tools/sdk)
and a JDK 21. Each build goes to a new folder of its own, nothing is removed.
The bridge's sources are left alone: a copy of them gets Android's ways of
downloading and of finding its folders.
"""
import io
import os
import re
import secrets
import shutil
import subprocess
import sys
import time
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
ENGINE = HERE.parent.parent
TOOLS = Path(os.environ.get("TOOLS", ENGINE.parent / "android-tools"))
APP = Path(os.environ.get("APP", ENGINE.parent / "into-play" / "dist"))
JDK = Path(os.environ.get("JDK", r"C:\Program Files\Microsoft\jdk-21.0.13.103-hotspot")) / "bin"
BT = TOOLS / "sdk" / "android-15"
LIB = TOOLS / "sdk" / "android-35" / "android.jar"
OUT = TOOLS / "builds" / time.strftime("%Y%m%d-%H%M%S")
RES = ENGINE / "forge-gui" / "res"

# What a game loads, and what those libraries lean on.
NETTY = ["common", "transport", "buffer", "codec", "codec-http", "handler", "resolver", "transport-native-unix-common"]
JARS = [ENGINE / "engine" / f"{j}.jar" for j in ["forge-into-play", "guava-33.3.1-jre", "failureaccess-1.0.2",
        *[f"netty-{n}-4.1.115.Final" for n in NETTY], "sentry-8.21.1", "gson-2.13.2", "tinylog-api-2.7.0", "tinylog-impl-2.7.0",
        "slf4j-api-2.0.16", "slf4j-tinylog-2.7.0", "commons-lang3-3.18.0", "commons-text-1.12.0", "commons-math3-3.6.1",
        "jgrapht-core-1.5.2", "jheaps-0.14", "apfloat-1.10.1", "org.jupnp-3.0.5", "org.jupnp.support-3.0.5", "xstream-1.4.21"]]
# A Forge of its own, when the installed one is in use or older than the sources.
if os.environ.get("FORGE_JAR"):
    JARS[0] = Path(os.environ["FORGE_JAR"])
# Adventure, quests, music, skins and ready-made decks are for Forge's own screens.
SKIP = {"adventure", "quest", "skins", "music", "conquest", "deckgendecks", "geneticaidecks", "effects", "puzzle",
        "cube", "rogue", "fonts", "draft", "sealed", "tutorial", "licenses"}


def run(*cmd, log=None):
    r = subprocess.run([str(c) for c in cmd], capture_output=True, text=True, encoding="utf-8", errors="replace")
    if log:
        (OUT / log).write_text(r.stdout + r.stderr, encoding="utf-8")
    if r.returncode:
        sys.exit(f"{Path(str(cmd[0])).name} failed:\n{(r.stdout + r.stderr)[-3500:]}")


def files(top):
    for d, dirs, names in os.walk(top):
        dirs.sort()
        for n in sorted(names):
            p = Path(d) / n
            yield p, p.relative_to(top).as_posix()


def code():
    src, classes, dex = OUT / "src", OUT / "classes", OUT / "dex"
    shutil.copytree(HERE / "src", src)
    look = src / "forge/gamemodes/match/input"
    shutil.copytree(ENGINE / "bridge/src/forge/gamemodes/match/input", look, dirs_exist_ok=True)
    for f in (ENGINE / "bridge/src/forge/intoplay").glob("*.java"):
        t = f.read_text(encoding="utf-8").replace("java.net.http.", "forge.intoplay.android.http.")
        t = t.replace('Paths.get("bridge"', 'Paths.get(System.getProperty("intoplay.home", "."), "bridge"')
        for pc, droid in [("java.util.HexFormat.of().formatHex(", "hex("), ("Files.readString(", "readString("), ("Files.writeString(", "writeString(")]:
            t = t.replace(pc, "forge.intoplay.android.Droid." + droid)
        t = re.sub(r"\b(?:java\.net\.)?URL(De|En)coder\.(de|en)code\(", r"forge.intoplay.android.Droid.\2code(", t)
        t = t.replace("InvocationHandler.invokeDefault(proxy, method, args)", "forge.intoplay.android.Droid.usual(method)")
        (src / "forge/intoplay" / f.name).write_text(t, encoding="utf-8")
    classes.mkdir()
    dex.mkdir()
    run(JDK / "javac.exe", "-nowarn", "-proc:none", "-encoding", "UTF-8", "--release", "17", "-d", classes,
        "-cp", ";".join(map(str, [LIB, *JARS])), *src.rglob("*.java"))
    run(JDK / "jar.exe", "cf", OUT / "bridge.jar", "-C", classes, ".")
    run(JDK / "java.exe", "-Xmx2g", "-cp", BT / "lib/d8.jar", "com.android.tools.r8.D8", "--release", "--min-api", "30",
        "--lib", LIB, "--output", dex, OUT / "bridge.jar", *JARS, log="d8.txt")
    return dex


def pack():
    """What the app unpacks the first time: the cards, as Forge's own zip, and the screen."""
    cards = io.BytesIO()
    with zipfile.ZipFile(cards, "w", zipfile.ZIP_DEFLATED) as c:
        for p, rel in files(RES / "cardsfolder"):
            if rel.endswith(".txt"):
                c.write(p, rel)
    with zipfile.ZipFile(OUT / "pack.zip", "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("forge-gui/res/cardsfolder/cardsfolder.zip", cards.getvalue(), zipfile.ZIP_STORED)
        for p, rel in files(RES):
            top = rel.split("/")[0]
            if top not in SKIP and top != "cardsfolder" and (top != "languages" or "en-US" in rel):
                z.write(p, "forge-gui/res/" + rel)
        for p, rel in files(APP):
            # Nobody's address goes to other people's devices.
            z.writestr("app/" + rel, re.sub(rb"(?<![\w.+-])[\w.+-]+@gmail\.com", b"", p.read_bytes()) if rel.endswith(".js") else p.read_bytes())


def assemble(dex):
    (OUT / "res/drawable").mkdir(parents=True)
    shutil.copy(APP / "icon-512.png", OUT / "res/drawable/icon.png")
    run(BT / "aapt2.exe", "compile", "--dir", OUT / "res", "-o", OUT / "res.zip")
    run(BT / "aapt2.exe", "link", "-o", OUT / "base.apk", "-I", LIB, "--manifest", HERE / "AndroidManifest.xml", "--min-sdk-version", "30",
        "--target-sdk-version", "35", "--version-code", str(int(time.time()) // 60), "--version-name", "test", OUT / "res.zip")
    with zipfile.ZipFile(OUT / "base.apk") as b, zipfile.ZipFile(OUT / "unsigned.apk", "w", zipfile.ZIP_DEFLATED) as z:
        for i in b.infolist():
            # Android reads this one in place, so it may not be compressed.
            z.writestr(i.filename, b.read(i), zipfile.ZIP_STORED if i.filename == "resources.arsc" else zipfile.ZIP_DEFLATED)
        for p, rel in files(dex):
            z.write(p, rel)
        z.write(OUT / "pack.zip", "assets/pack.zip", zipfile.ZIP_STORED)
        services, seen = {}, set()
        for j in JARS:
            with zipfile.ZipFile(j) as s:
                for i in s.infolist():
                    n = i.filename
                    if i.is_dir() or n == "META-INF/MANIFEST.MF" or re.match(r"META-INF/(maven|versions|native-image)/", n) \
                            or re.search(r"\.(class|java|html|SF|RSA|DSA|so|jnilib|dll)$", n):
                        continue
                    if n.startswith("META-INF/services/"):
                        services.setdefault(n, []).append(s.read(i).decode())
                    elif n not in seen:
                        seen.add(n)
                        z.writestr(n, s.read(i))
        for n, parts in services.items():
            z.writestr(n, "\n".join(parts))
    run(BT / "zipalign.exe", "4", OUT / "unsigned.apk", OUT / "aligned.apk")
    # A key of this PC's own, for test copies only; it stays out of git.
    key, word = TOOLS / "test.keystore", TOOLS / "test.pass"
    if not key.exists():
        word.write_text(secrets.token_hex(16))
        run(JDK / "keytool.exe", "-genkeypair", "-keystore", key, "-storepass:file", word, "-alias", "test", "-keyalg", "RSA",
            "-keysize", "2048", "-validity", "3650", "-dname", "CN=Into Play test")
    apk, signer = OUT / "Into-Play-test.apk", [JDK / "java.exe", "-jar", BT / "lib/apksigner.jar"]
    run(*signer, "sign", "--ks", key, "--ks-pass", f"file:{word}", "--out", apk, OUT / "aligned.apk")
    run(*signer, "verify", apk)
    return apk


OUT.mkdir(parents=True)
made = code()
pack()
apk = assemble(made)
print(apk, apk.stat().st_size // 1000000, "MB")
