#!/usr/bin/env python3
"""Build against the installed IntelliJ IDEA SDK. Nothing is resolved from a network."""
import argparse
import hashlib
import io
import json
import os
import platform
from pathlib import Path
import subprocess
import sys
import tempfile
import shutil
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parent


def find_ide():
    if os.environ.get("IDEA_HOME"):
        home = Path(os.environ["IDEA_HOME"]).expanduser().resolve()
        return home / "Contents" if home.suffix == ".app" else home
    if os.name == "nt":
        folders = [Path(os.environ.get("ProgramFiles", "C:/Program Files")) / "JetBrains",
                   Path(os.environ.get("LOCALAPPDATA", ".")) / "Programs"]
        candidates = [p for folder in folders for p in sorted(folder.glob("IntelliJ IDEA*"), reverse=True)]
    elif sys.platform == "darwin":
        candidates = [Path("/Applications/IntelliJ IDEA.app/Contents")]
    else:
        candidates = [Path("/opt/idea"), Path("/snap/intellij-idea/current")]
        if shutil.which("idea"):
            candidates.insert(0, Path(shutil.which("idea")).resolve().parents[1])
    return next((p for p in candidates if (p / "lib").is_dir()), None)


IDE = find_ide()
if not IDE:
    sys.exit("Set IDEA_HOME to an IntelliJ IDEA installation directory.")
KOTLIN = IDE / "plugins/Kotlin/kotlinc"
JDK = Path(os.environ.get("CDI_JDK", IDE / ("jbr/Contents/Home" if sys.platform == "darwin" else "jbr")))
JAVA = JDK / "bin" / ("java.exe" if os.name == "nt" else "java")
MAIN = ROOT / "src/main"
sys.dont_write_bytecode = True


def archive(entries):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as out:
        for name, data in sorted(entries):
            info = zipfile.ZipInfo(name)
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            out.writestr(info, data, zipfile.ZIP_DEFLATED, compresslevel=9)
    return buf.getvalue()


def compile_kt(source, dest, classpath, friend=None):
    options = ["-Xfriend-paths=" + str(friend)] if friend else []
    # An argument file avoids both shell expansion and the Windows command line limit.
    # The isolated GUI probe inlines the 263 SDK's project-opening DSL, compiled for its bundled JBR 25.
    target = "25" if source == ROOT / "src/ideTest" else "21"
    args = ["-kotlin-home", str(KOTLIN), "-jvm-target", target, "-module-name", dest.name,
            "-classpath", os.pathsep.join(map(str, classpath)), "-d", str(dest), *options,
            *map(str, sorted((source / "kotlin").rglob("*.kt")))]
    argfile = dest.with_suffix(".args")
    argfile.write_text("\n".join(json.dumps(a, ensure_ascii=False) for a in args), encoding="utf-8")
    subprocess.run([str(JAVA), "-Xmx1024m", "-XX:ActiveProcessorCount=2", "-XX:-UsePerfData",
                    "-Djava.io.tmpdir=" + str(dest.parent), "-Duser.home=" + str(dest.parent),
                    "-cp", str(KOTLIN / "lib/*"), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "@" + str(argfile)], check=True)
    entries = []
    for root in (dest, source / "resources"):
        for item in root.rglob("*"):
            if item.is_symlink():
                sys.exit(f"Refusing to package a symbolic link: {item.name}")
            if item.is_file():
                name = item.relative_to(root).as_posix()
                if root == dest or name == "META-INF/plugin.xml" or (
                        name.startswith(("icons/", "META-INF/pluginIcon")) and name.endswith(".svg")) or (
                        name.startswith("messages/CodeDiffInboxBundle") and name.endswith(".properties")):
                    entries.append((name, item.read_bytes()))
    if source == MAIN:
        entries.append(("META-INF/LICENSE", (ROOT / "LICENSE").read_bytes()))
    return archive(entries)


def verify(path, cli, temp):
    expected = "d6cc1c1f17761bb5efff187f98b63fb792c7ef2a2fb9202bb5dbea05ebc02bfa"
    if not cli or not cli.is_file() or hashlib.sha256(cli.read_bytes()).hexdigest() != expected:
        sys.exit("Pass --verifier with the official verifier-cli-1.411-all.jar listed in README.md.")
    reports = temp / "reports"
    result = subprocess.run([
        str(JAVA), "-Xmx1100m", "-XX:ActiveProcessorCount=2", "-XX:-UsePerfData",
        "-Duser.home=" + str(temp), "-Djava.io.tmpdir=" + str(temp), "-Djava.awt.headless=true",
        "-Dhttp.proxyHost=127.0.0.1", "-Dhttps.proxyHost=127.0.0.1", "-Dhttp.proxyPort=1", "-Dhttps.proxyPort=1",
        "-jar", str(cli.resolve()), "check-plugin", str(path), str(IDE), "-offline", "-runtime-dir", str(JDK),
        "-verification-reports-dir", str(reports), "-suppress-internal-api-usages", "no"],
        cwd=temp, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, encoding="utf-8", errors="replace")
    verdicts = list(reports.rglob("verification-verdict.txt"))
    if result.returncode or len(verdicts) != 1 or verdicts[0].read_text(encoding="utf-8").strip() != "Compatible":
        print(result.stdout[-8000:])
        sys.exit("Plugin Verifier did not return a clean Compatible verdict.")
    for report in sorted(verdicts[0].parent.glob("*.txt")):
        if report.name not in ("dependencies.txt", "telemetry.txt", "verification-verdict.txt") and report.stat().st_size:
            print(report.read_text(encoding="utf-8")[:4000])
            sys.exit("Review the additional compatibility findings.")
    print("Plugin Verifier 1.411 · Compatible")
    print("\n".join(line for line in result.stdout.splitlines() if "Plugin dev.codediffinbox:" in line
                    or "can probably be enabled" in line or "amount of plugins and dependencies downloaded" in line))


def run():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--focus", action="store_true", help="IDE 测试时切换到独立的测试窗口 20 次")
    parser.add_argument("--reopen", action="store_true", help="再次启动隔离测试实例，检查进度持久化")
    parser.add_argument("task", nargs="?", choices=["build", "verify", "test", "bench", "ide-test", "ide-bench"], default="build")
    parser.add_argument("--screenshots", type=Path, help="Export synthetic UI captures to a new folder")
    parser.add_argument("--english", action="store_true", help="Use the English UI in the IDE test")
    parser.add_argument("--verifier", type=Path, help="Local JetBrains Plugin Verifier 1.411 all-in-one JAR")
    args = parser.parse_args()
    try:
        os.nice(10)
    except (AttributeError, PermissionError):
        print("当前环境不允许调整进程优先级，仍限制构建和测试 JVM 的并行度。", flush=True)
    meta = IDE / ("Resources/product-info.json" if sys.platform == "darwin" else "product-info.json")
    info = json.loads(meta.read_text(encoding="utf-8"))
    build = tuple(map(int, info["buildNumber"].split(".")))
    if build[0] != 263 or build < (263, 9005, 84):
        sys.exit("Use IDEA 2026.3.2 (263.9005.84) or a later 263 build. Set IDEA_HOME as needed.")
    if not JAVA.is_file() or not (KOTLIN / "lib/kotlin-compiler.jar").is_file():
        sys.exit("The bundled JBR and Kotlin compiler are required. Check IDEA_HOME and CDI_JDK.")
    print("IDEA", info["version"], info["buildNumber"], "JDK", JDK, flush=True)
    cp = sorted((IDE / "lib").glob("*.jar"))
    cp.append(IDE / "plugins/platform-vcs-plugin/lib/modules/intellij.platform.vcs.jar")
    cp.append(IDE / "plugins/platform-vcs-plugin/lib/modules/intellij.platform.vcs.impl.jar")
    with tempfile.TemporaryDirectory(prefix="code-diff-inbox-") as folder:
        temp = Path(folder).resolve()
        for key in ("TMPDIR", "TEMP", "TMP"):
            os.environ[key] = str(temp)
        os.environ["XDG_CONFIG_HOME"] = str(temp / "xdg")
        os.environ["HOME"] = str(temp)
        os.environ["GIT_CONFIG_GLOBAL"] = str(temp / "only-test.gitconfig")
        os.environ["GIT_CONFIG_SYSTEM"] = str(temp / "test-system.config")
        os.environ.pop("GIT_CONFIG_NOSYSTEM", None)
        classes = temp / "codeDiffInbox"
        jar = compile_kt(MAIN, classes, cp)
        version = ET.parse(MAIN / "resources/META-INF/plugin.xml").findtext("version")
        path = ROOT / "dist" / ("CodeDiffInbox-" + version + ".zip")
        jar_name = "CodeDiffInbox/lib/code-diff-inbox.jar"
        print("JAR SHA-256", hashlib.sha256(jar).hexdigest(), flush=True)
        if args.task == "build":
            path.parent.mkdir(exist_ok=True)
            data = archive([(jar_name, jar)])
            if not path.exists() or path.read_bytes() != data:
                path.write_bytes(data)
            print("ZIP SHA-256", hashlib.sha256(data).hexdigest(), flush=True)
            print(path, len(data), "bytes")
            return
        if args.task == "verify" or args.task.startswith("ide-"):
            if not path.is_file() or path.read_bytes() != archive([(jar_name, jar)]):
                sys.exit("Missing or stale ZIP. Run python3 build.py build first.")
            with zipfile.ZipFile(path) as release:
                jar = release.read(jar_name)
            print("Testing ZIP", hashlib.sha256(path.read_bytes()).hexdigest(), flush=True)
            if args.task == "verify":
                verify(path, args.verifier, temp)
                return
            from tests.ide_test import run_ide
            probe = compile_kt(ROOT / "src/ideTest", temp / "probe", [classes, *cp], classes)
            arch = {"arm64": "aarch64", "amd64": "x86_64"}.get(platform.machine().lower(), platform.machine())
            launch = next((item for item in info["launch"] if item.get("arch") == arch), info["launch"][0])
            run_ide(IDE, launch, temp, jar, probe, args.focus, args.task == "ide-bench", args.reopen,
                    args.screenshots, args.english)
            return
        tests = temp / "tests"
        compile_kt(ROOT / "src/test", tests, [classes, *cp], classes)
        test_cp = [tests, classes, MAIN / "resources", KOTLIN / "lib/kotlin-stdlib.jar",
                   IDE / "lib/intellij.libraries.kotlinx.coroutines.core.jar"]
        meter = ["/usr/bin/time", "-l"] if args.task == "bench" and sys.platform == "darwin" else []
        subprocess.run([*meter, str(JAVA), "-ea", "-XX:-UsePerfData", "-Duser.language=zh", "-Duser.country=CN", "-Xmx512m", "-XX:ActiveProcessorCount=2",
                        "-Djava.io.tmpdir=" + str(temp),
                        "-Duser.home=" + str(temp),
                        "-cp", os.pathsep.join(map(str, test_cp)), "dev.codediffinbox.TestsKt", args.task],
                       cwd=temp, check=True)


if __name__ == "__main__":
    try:
        run()
    except subprocess.CalledProcessError as error:
        sys.exit(error.returncode)
