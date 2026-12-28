"""Launch only the IDE bundled runtime with an empty, private user home."""
import os
import shutil
import sys
from pathlib import Path
import subprocess


def environment(home):
    env = {k: os.environ[k] for k in ("SystemRoot", "WINDIR", "SystemDrive", "DISPLAY", "XAUTHORITY",
                                      "WAYLAND_DISPLAY", "XDG_RUNTIME_DIR", "PATH") if k in os.environ}
    env.update(HOME=str(home), USERPROFILE=str(home), LANG="en_US.UTF-8", GIT_CONFIG_NOSYSTEM="1",
               GIT_CONFIG_GLOBAL=str(home / "empty-config"), GIT_TERMINAL_PROMPT="0", GIT_OPTIONAL_LOCKS="0")
    for key in ("TMPDIR", "TEMP", "TMP"):
        env[key] = str(home.parent / "tmp")
    return env


def git(root, *args):
    home = root.parent / "home"
    binary = shutil.which("git")
    if not binary:
        raise SystemExit("Add Git to PATH for sandbox tests.")
    return subprocess.check_output([binary, "-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                                    "-c", "core.hooksPath=" + str(home / "no-hooks"), "-c", "core.autocrlf=false",
                                    "-c", "maintenance.auto=false", "-c", "gc.auto=0",
                                    "-C", str(root), *args], env=environment(home))


def java_sources(tree, updated):
    groups = {
        "main/config": ["CanvasOptions"],
        "main/format": ["DocumentFormat"],
        "main/graphics/renderers": ["Brush", "Layer"],
        "main/graphics/renderers/text/layout": [
            "Alignment", "BaselineGrid", "GlyphCache", "Hyphenation", "LineLayout", "Outline",
            "ParagraphDirectionAndAlignmentResolver", "TextFlow", "WrapMode"],
        "main/palette": ["ColorSpace", "Swatches"],
        "main/view": ["Zoom"],
        "test/config": ["CanvasOptions"],
        "test/view": ["ZoomTest"],
    }
    for group, types in groups.items():
        scope, namespace = group.split("/", 1)
        package = "org/example/canvas/" + namespace
        folder = tree / "sketchpad/src" / scope / "java" / package
        folder.mkdir(exist_ok=True, parents=True)
        for name in types:
            limit = 64 if updated else 16
            code = (f"package {package.replace('/', '.')};\n\n"
                    f"public final class {name} {{\n"
                    f"    private static final int MAX_LAYERS = {limit};\n\n"
                    "    public boolean canAddLayer(int count) {\n"
                    "        return count >= 0 && count < MAX_LAYERS;\n"
                    "    }\n"
                    "}\n")
            if name == "CanvasOptions" and scope == "main":
                guard = "count >= 0 && count < MAX_LAYERS" if updated else "count < MAX_LAYERS"
                extra = ("\n    public int remainingLayers(int count) {\n"
                         "        return Math.max(0, MAX_LAYERS - count);\n"
                         "    }\n") if updated else ""
                code = (f"package {package.replace('/', '.')};\n\n"
                        "public final class CanvasOptions {\n"
                        f"    private static final int MAX_LAYERS = {limit};\n"
                        "    private final int width;\n"
                        "    private final int height;\n\n"
                        "    public CanvasOptions(int width, int height) {\n"
                        "        this.width = width;\n"
                        "        this.height = height;\n"
                        "    }\n\n"
                        "    public boolean canAddLayer(int count) {\n"
                        f"        return {guard};\n"
                        "    }\n"
                        f"{extra}\n"
                        "    public long pixelCount() {\n"
                        "        return (long) width * height;\n"
                        "    }\n"
                        "}\n")
            (folder / (name + ".java")).write_text(code, encoding="utf-8")


def fixture(temp, bench):
    root = temp / "project"
    other = temp / "审查 分支"
    root.mkdir()
    git(root, "init", "-q", "-b", "master")
    (root / ".gitignore").write_text(".idea/\n*.iml\n")
    (root / "base.txt").write_text("baseline\n")
    if bench:
        for i in range(2458):
            p = root / "text" / str(i // 100) / ("%04d.txt" % i)
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text("example " + str(i))
        git(root, "add", "text")
    else:
        java_sources(root, False)
        git(root, "add", "sketchpad")
    git(root, "add", ".gitignore", "base.txt")
    git(root, "commit", "-qm", "baseline")
    git(root, "update-ref", "refs/remotes/origin/master", "HEAD")
    git(root, "worktree", "add", "-q", "-b", "feature/review", str(other))
    if bench:
        for i in range(8):
            git(root, "worktree", "add", "-q", "--no-checkout", "-b", f"peer{i}", str(temp / f"peer{i}"))
    else:
        java_tree = temp / "Another tree"
        git(root, "worktree", "add", "-q", "-b", "feature/layers", str(java_tree))
        java_sources(java_tree, True)
        git(java_tree, "commit", "-qam", "extend canvas layer limit")
        git(root, "worktree", "lock", str(other))
    git(root, "switch", "-q", "-c", "feature/current")
    for i in range(1, 41):
        for tree in [root, other]:
            rows = [f"val row{row} = {i}\n" for row in range(1200)]
            if i == 17 and not bench:
                rows[602] = f"val row602 = {i} // " + "horizontal " * 28 + "\n"
            (tree / f"File{i:02d}.kt").write_text("".join(rows))
    for tree in [root, other]:
        if bench:
            for i in range(8):
                git(tree, "add", "--", *[f"File{n:02d}.kt" for n in range(1, 41) if n % 8 == i])
                git(tree, "commit", "-qm", "review " + str(i))
            assert git(tree, "ls-files", "-z").count(b"\0") == 2500
            if tree == other:
                for i in range(960):
                    (tree / "text" / str(i // 100) / ("%04d.txt" % i)).write_text(f"modified {i}\n")
            continue
        git(tree, "add", "--", ".")
        git(tree, "commit", "-qm", "review")
        (tree / "pending.txt").write_text("staged")
        git(tree, "add", "pending.txt")
        (tree / "pending.txt").write_text("final disk text")
        (tree / "untracked.txt").write_text("not added")
    if not bench:
        # Keep Update Project confined to an actual local remote, with a stale review base.
        remote = temp / "upstream.git"
        git(root, "clone", "--bare", "--no-hardlinks", "-q", ".", str(remote))
        git(root, "remote", "add", "origin", str(remote))
        git(root, "fetch", "-q", "origin")
        git(root, "branch", "--set-upstream-to=origin/feature/current")
        git(root, "update-ref", "refs/remotes/origin/check-base", "master")
        git(root, "update-ref", "refs/remotes/origin/missing-upstream", "master")
        git(remote, "update-ref", "refs/heads/check-base", "HEAD")
        (root / ".idea").mkdir()
        (root / ".idea/vcs.xml").write_text(
            '<project version="4"><component name="VcsDirectoryMappings">'
            '<mapping directory="$PROJECT_DIR$" vcs="Git"/></component></project>')
    return root


def run_ide(ide, launch, temp, jar, probe, focus, bench, reopen, screenshots, english):
    if focus and sys.platform != "darwin":
        raise SystemExit("--focus uses an optional macOS window helper.")
    if screenshots:
        screenshots = screenshots.expanduser().resolve()
        screenshots.mkdir(parents=True, exist_ok=False)
    for name in ["config/options", "system", "plugins", "log", "home", "tmp"]:
        (temp / name).mkdir(parents=True, exist_ok=True)
    # 263 的插件更新检查独立于 IDE 更新。只在新建的隔离配置里停用两者。
    (temp / "config/options/updates.xml").write_text(
        '<application>\n'
        '  <component name="UpdatesConfigurable">\n'
        '    <option name="CHECK_NEEDED" value="false" />\n'
        '    <option name="PLUGINS_CHECK_NEEDED" value="false" />\n'
        '    <option name="PLUGINS_AUTO_UPDATE" value="false" />\n'
        '  </component>\n'
        '</application>\n', encoding="utf-8")
    # 插件市场的更新器不一定使用 JVM 代理。只给测试 JVM 提供本地解析和回环插件源。
    (temp / "hosts").write_text("127.0.0.1 localhost\n::1 localhost\n", encoding="ascii")
    project = fixture(temp, bench)
    if focus:
        subprocess.run(["/usr/bin/clang", "-fobjc-arc", "-fno-modules", "-framework", "Cocoa",
                        str(Path(__file__).with_name("FocusPeer.m")), "-o", str(temp / "FocusPeer")],
                       cwd=temp, check=True)
    for name, filename, data in [("CodeDiffInbox", "code-diff-inbox.jar", jar), ("Probe", "Probe.jar", probe)]:
        lib = temp / "plugins" / name / "lib"
        lib.mkdir(parents=True)
        (lib / filename).write_bytes(data)
    relative_to = ide / "Resources" if sys.platform == "darwin" else ide
    options = (relative_to / launch["vmOptionsFilePath"]).read_text(encoding="utf-8").splitlines()
    options = [s for s in options if s and not s.startswith(("#", "-XX:+HeapDump"))]
    options += [s.replace("$APP_PACKAGE", str(ide.parent)).replace("$IDE_HOME", str(ide)) for s in launch["additionalJvmArguments"]]
    options += ["-Didea." + s + ".path=" + str(temp / s) for s in ["config", "system", "log", "plugins"]]
    options += ["-XX:ActiveProcessorCount=2", "-Didea.home.path=" + str(ide), "-Duser.home=" + str(temp / "home"),
                "-Djava.io.tmpdir=" + str(temp / "tmp"), "-Dcode.diff.inbox.test.root=" + str(temp),
                "-Didea.is.integration.test=true", "-Didea.trust.all.projects=true", "-Dsplash=false",
                "-Dij.load.shell.env=false", "-Didea.disable.collect.statistics=true",
                "-Djb.consents.confirmation.enabled=false",
                "-Didea.suppress.statistics.report=true", "-Dide.skip.plugin.auto.update=true",
                "-Djdk.net.hosts.file=" + str(temp / "hosts"), "-Didea.plugins.host=https://127.0.0.1:1",
                "-Dide.no.platform.update=true", "-Di18n.locale=" + ("en" if english else "zh-CN"), "-Djava.net.useSystemProxies=false",
                "-Dhttp.proxyHost=127.0.0.1", "-Dhttps.proxyHost=127.0.0.1", "-Dhttp.proxyPort=1",
                "-Dhttps.proxyPort=1", "-DcloseIDESilentlyOnStartupErrorInTests=true",
                "-Didea.required.plugins.id=dev.codediffinbox,dev.codediffinbox.tests"]
    classpath = os.pathsep.join(str(ide / "lib" / name) for name in launch["bootClassPathJarNames"])
    if bench:
        options.append("-Dcode.diff.inbox.test.bench=true")
    if screenshots:
        options.append("-Dcode.diff.inbox.test.screenshots=true")
    if english:
        options.append("-Dcode.diff.inbox.test.english=true")
    java = [str((relative_to / launch["javaExecutablePath"]).resolve()), *options]
    main = ["-cp", classpath, launch["mainClass"], str(project)]
    env = environment(temp / "home")
    print("IDE sandbox", temp, flush=True)
    try:
        launch_probe(java + main, temp, env, "result")
    finally:
        if screenshots:
            for image in temp.glob("*.png"):
                if image.stem in {"review", "compact", "flat", "collapsed", "narrow", "icons",
                                  "filtered", "split", "worktrees", "disk", "failed", "empty", "summary",
                                  "marked", "pair", "small", "unreviewed", "no-base", "wrap", "find"}:
                    shutil.copyfile(image, screenshots / image.name)
    if reopen and not bench:
        state = temp / "config/options/codeDiffInboxProgress.xml"
        data = state.read_text(encoding="utf-8")
        if "File17.kt" not in data or any(s in data for s in ["val row", "// new ", "final disk text"]):
            raise SystemExit("审查进度未保存或含源码片段")
        print("IDE options", len(data.encode()), "bytes")
        launch_probe(java + ["-Dcode.diff.inbox.test.reopen=true"] + main, temp, env, "restored")


def launch_probe(cmd, temp, env, name):
    log = temp / (name + ".log")
    try:
        with log.open("wb") as stream:
            result = subprocess.run(cmd, cwd=temp, env=env, stdout=stream, stderr=subprocess.STDOUT, timeout=240)
    except subprocess.TimeoutExpired:
        result = subprocess.CompletedProcess(cmd, 124)
    report = temp / (name + ".txt")
    if report.exists():
        print(report.read_text(encoding="utf-8"))
    ide_log = temp / "log/idea.log"
    errors = []
    if ide_log.exists():
        lines = ide_log.read_text(encoding="utf-8", errors="replace").splitlines()
        errors = [s[:300] for s in lines if (" SEVERE " in s or " ERROR " in s) and
                  ("Code Diff Inbox" in s or "dev.codediffinbox" in s)]
    if errors:
        print("\n".join(errors[:10]))
    updates = temp / "system/plugins/plugins-auto-update"
    if any(updates.glob("*.zip")):
        raise SystemExit("隔离实例意外下载了插件更新，结果无效。请检查测试实例的更新设置。")
    if result.returncode or errors or not report.exists() or not report.read_text(encoding="utf-8").endswith("PASS\n"):
        for path in [log, temp / "log/idea.log"]:
            if path.exists():
                lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
                print("\n".join(s[:360] for s in lines if " SEVERE " in s or " ERROR " in s or
                                "Exception" in s or "dev.codediffinbox" in s)[-4500:])
        raise SystemExit("IDE 测试失败，退出码 " + str(result.returncode))
