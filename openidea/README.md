# Code Diff Inbox for OpenIDEA

Review a Git branch in one tab while an agent keeps working in another worktree. The comparison stays fixed until you refresh it. Mark files as you go and click the progress count to see what still needs review.

[中文使用说明](#中文使用说明) · [Download 0.1.0](https://github.com/usongon/code-diff-inbox/releases/tag/openidea-v0.1.0) · [IntelliJ IDEA edition](../README.md) · [MITNC-1.0](LICENSE)

## Install

Use **OpenIDEA 0.1.63** or a compatible release with plugin API 1.26, **Git 2.45+** and a trusted local project. The plugin ID is `usongon.code-diff-inbox`.

1. [Download the disk package](https://github.com/usongon/code-diff-inbox/releases/download/openidea-v0.1.0/usongon.code-diff-inbox-0.1.0-local.oiplugin) and its [SHA-256 file](https://github.com/usongon/code-diff-inbox/releases/download/openidea-v0.1.0/usongon.code-diff-inbox-0.1.0-local.oiplugin.sha256). On macOS, run `shasum -a 256 -c usongon.code-diff-inbox-0.1.0-local.oiplugin.sha256` in the download directory.
2. Open **Settings → Plugins → Manage Plugins → Install Plugin from Disk** and select the intact `-local.oiplugin`. This file is unsigned. Check the source, digest, requested permissions and local Git executable before installing. The signed file is for the marketplace. An IDE whose index does not yet know the publisher can reject it with `unknown publisher`.
3. In **Tools → Code Diff Inbox** or **Find Action**, choose a review. If the project has several Git repositories, select one.

| Command | macOS | Windows / Linux |
| --- | --- | --- |
| Committed Diff | ⌃⌥⌘D | Ctrl+Alt+Shift+R then Ctrl+D |
| Disk Snapshot Diff | ⌃⌥⌘S | Ctrl+Alt+Shift+R then Ctrl+S |
| Review Another Worktree | ⌃⌥⌘W | Ctrl+Alt+Shift+R then Ctrl+W |

## Review a change

- **Committed** compares the common ancestor of the base branch and the worktree's HEAD with that HEAD. Reopening uses the same commits while available. Turn off **Resume** in settings to start at the latest local commits instead.
- **Disk snapshot** compares that same starting point with the saved working tree, including staged, unstaged and non-ignored untracked files. The saved version wins when the index and disk differ. Save editor buffers first if you want those edits included. Reopening captures the disk again.
- **Another worktree** opens its own tab without checking out the branch. Use the branch selector to switch worktrees in the current mode. Switching modes keeps separate reviews.
- **Filter** by file, path, dotted package name or pre-rename path. Select a file for the native read-only preview. Double-click or press Enter to open the full diff. The source button opens the live file in the current repository. Files in another worktree and deleted files have no source shortcut here.
- **Mark reviewed** records the exact pair. Click the progress count to show only pending files. Marking a pending file advances to the next match. **Refresh to latest** keeps marks only for unchanged comparisons. The plugin remembers the selected file and grouping. OpenIDEA manages the diff viewport.

Set **Settings → Tools → Code Diff Inbox → Base branch** to `origin/main`, `main`, or a full local ref such as `refs/remotes/upstream/release`. The default `auto` looks for `origin/HEAD`, `origin/master`, `master`, `origin/main`, then `main`. These are local refs. Update your repository separately for newer remote commits.

## Permissions and privacy

| Permission | Why the plugin asks |
| --- | --- |
| `process:git` | OpenIDEA classifies program execution as high risk. The plugin needs the local Git CLI to enumerate linked worktrees, find the merge base, read immutable objects and capture saved files, including a selected worktree outside the open project. |
| `vcs.read` | Discover Git roots in the active project for the repository picker. |
| `project.read` | Identify the project and open live source files on request. |
| `storage` | Save file and comparison fingerprints, commit IDs and grouping preferences on this machine. |

Use trusted repositories, linked worktrees and a trusted Git installation. The plugin sends fixed argument lists to Git without a shell. It requests no network, project-write or editor-write permission. It does not run fetch, checkout, add, commit or push. It disables lazy fetching, external diffs, text conversion, configured clean/process filters and optional index locks. It does no telemetry or background polling. Git and the filesystem can perform their own bookkeeping.

Saved text lives in memory. The web toolbar receives labels, paths and progress. The IDE's native review gets the diff. History keys separate worktree, branch, resolved base and mode. History excludes source text, raw file paths and search strings. Fingerprints are matching aids, not encryption. **Tools → Code Diff Inbox → Clear Review History** asks before clearing progress across all projects.

## Limits

Up to 5,000 changed files per review, 2 MiB per preview side and 32 MiB of retained working text shared across disk reviews. Binary files, non-UTF-8 content, oversized files, symlinks and submodules can show a summary. Files without a stable identity cannot be marked. Ignored untracked files and nested repositories are skipped. The disk view uses Git's view of saved content, including applicable attribute rules. If files keep changing during capture, retry after the writer pauses. Use UTF-8 paths.

## Build and test

Use Python 3.11+, Rust stable with the `wasm32-wasip2` target and the [official plugin CLI](https://github.com/l0ng-ai/openidea/blob/v0.1.63/plugins/README.md). Run from the repository root.

```sh
rustup target add wasm32-wasip2
cargo install --locked --git https://github.com/l0ng-ai/openidea --tag v0.1.63 ide-host --bin openidea-plugin
python3 openidea/build.py
```

The build runs Git regression tests, compiles the locked Wasm component and validates the local package in `dist/`. Pass `--tool /path/to/openidea-plugin` for a CLI outside PATH. Add `--host-test` to install and run the package in a disposable OpenIDEA host with real Git and Wasmtime. The host is a pinned dependency of the separate test crate and needs no upstream edits. Its first build downloads and compiles the IDE backend.

For a publisher build, add `--key /path/outside/the/repo/publisher.key --host-test`. This also generates the signed package, verifies it through a local marketplace index, checks both builds and writes SHA-256 files and first-submission registry templates. Preserve existing keys and version entries on future submissions. The build never publishes anything.

The source and package use [MIT + NO CLAUDE (MITNC-1.0)](LICENSE). See Section 2 for excluded parties.

## 中文使用说明

需要 **OpenIDEA 0.1.63 或兼容插件 API 1.26 的版本**、**Git 2.45 及以上**和受信任的本地仓库。

1. 下载[本地安装包](https://github.com/usongon/code-diff-inbox/releases/download/openidea-v0.1.0/usongon.code-diff-inbox-0.1.0-local.oiplugin)和[校验文件](https://github.com/usongon/code-diff-inbox/releases/download/openidea-v0.1.0/usongon.code-diff-inbox-0.1.0-local.oiplugin.sha256)。在「设置 → 插件 → 管理插件 → 从磁盘安装插件」选择完整的 `-local.oiplugin`。本地包未签名，请核对来源、校验值、权限和 Git 路径。另一个签名包供市场使用，发布者尚未录入索引时直接安装会提示 `unknown publisher`。
2. 从「工具 → Code Diff Inbox」或「查找操作」打开「已提交差异」「磁盘快照差异」或「审查其他工作树」。macOS 快捷键依次为 ⌃⌥⌘D、⌃⌥⌘S、⌃⌥⌘W。Windows 和 Linux 先按 Ctrl+Alt+Shift+R，松开后分别按 Ctrl+D、Ctrl+S、Ctrl+W。
3. 两种模式都从基准分支与当前分支的共同祖先开始。「已提交」固定到 HEAD，重开时默认恢复上次的提交。「磁盘快照」以磁盘上的实际保存结果为准，包含暂存、未暂存和未忽略的新文件，重开时重新取样。未保存的编辑器内容不参与比较。
4. 点击分支名选择工作树，无需切换分支。可按文件名、路径、包名或重命名前的路径筛选。单击文件预览，双击或按 Enter 打开完整只读差异。右上角的源文件按钮打开当前仓库里的实际文件。
5. 点击「标为已审」，再点进度数字即可只看待审文件。在待审列表标记后会自动前进。「刷新至最新」会保留内容未变的标记。进度按工作树、分支、基准和模式隔离，重开可恢复文件选择。滚动位置由 OpenIDEA 管理。

在「设置 → 工具 → Code Diff Inbox」可设置基准分支，例如 `origin/main`。自动模式依次查找本地已有的 `origin/HEAD`、`origin/master`、`master`、`origin/main`、`main`。需要远端新提交时，请先自行更新仓库。

插件调用本地 Git 枚举工作树、计算共同祖先和读取改动。OpenIDEA 将执行程序列为高风险权限。请只使用受信任的仓库、关联工作树和 Git 程序。插件不拉取远端、不切换分支、不上传代码。磁盘快照正文只在内存中保留，本地记录包含文件和改动指纹、提交号、分组偏好。可在工具菜单选择「清除审查记录」并确认，清除所有项目的进度。

每个审查最多 5,000 个改动文件，每侧文本预览上限 2 MiB，磁盘标签共用 32 MiB 的工作文件正文预算。二进制、非 UTF-8、超大文件、符号链接和子模块可能只显示摘要。采用 [MITNC-1.0](LICENSE) 源码可用许可，第 2 条列明适用限制。
