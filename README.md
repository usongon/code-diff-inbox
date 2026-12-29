<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="src/main/resources/META-INF/pluginIcon_dark.svg">
    <img src="src/main/resources/META-INF/pluginIcon.svg" width="80" height="80" alt="">
  </picture>
</p>

<h1 align="center">Code Diff Inbox</h1>
<p align="center"><strong>Your agents keep coding. You keep your place.</strong></p>

<p align="center">
  <a href="docs/zh-CN.md">中文使用指南</a> ·
  <a href="openidea/README.md">OpenIDEA</a> ·
  <a href="#install">Install</a> ·
  <a href="#shortcuts">Shortcuts</a> ·
  <a href="PRIVACY.md">Privacy</a> ·
  <a href="docs/TEST_REPORT.md">Test report</a> ·
  <a href="LICENSE">MITNC-1.0</a>
</p>

**Using OpenIDEA?** [Install the OpenIDEA edition](openidea/README.md) for OpenIDEA 0.1.63 and compatible releases. It uses a separate WebAssembly package and local Git comparisons. The guide below covers IntelliJ IDEA.

Review code from multiple AI agents across Git worktrees in **one IntelliJ IDEA window**. Open a read-only diff, mark the files you've checked and come back to the same line while an agent keeps editing or committing.

![A read-only diff in a linked worktree. The reviewed count and check mark show which file has been checked.](docs/review-en.png)

## Review while agents are working

One agent changes the layer limit in `CanvasOptions.java`. While you review it, a second agent finishes a keyboard shortcut in another worktree. The first agent then commits a follow-up.

1. **Keep reading.** The diff stays on the version you opened. Switch to another app or review the second worktree. When you return, the tab remembers the top line and pixel offset, even if you only scrolled with a trackpad.
2. **Mark what you've checked.** Click the check mark beside the filename. Click the reviewed count (such as **Reviewed 1/18** above) to see only the files left to review. Marking a file in that view advances to the next match.
3. **Refresh on your terms.** When you're ready for the fix, click **Refresh to Latest**. Unchanged diffs keep their marks. Changed files need another look. The viewer uses nearby lines to find your place and tells you when it has to fall back.

Code Diff Inbox reads local Git data. It works with any coding agent and with changes you make yourself. You choose which worktree to open. There is no agent integration, automatic polling or code upload.

## Install

Use IntelliJ IDEA **2026.3.2** (build `263.9005.84`) or a later patch in the 263 line and a local **Git 2.45+**. One installation serves all projects in that IDE profile. The plugin ID is `dev.codediffinbox`.

Find [Code Diff Inbox on JetBrains Marketplace](https://plugins.jetbrains.com/plugin/37847-code-diff-inbox) under **Settings → Plugins → Marketplace**. If you installed the December 28 GitHub build of 1.0.1, reinstall the ZIP below for the F7 fix. Both builds use the same version number.

To install from disk, follow these steps.

1. [Download CodeDiffInbox-1.0.1.zip](https://github.com/usongon/code-diff-inbox/releases/download/v1.0.1/CodeDiffInbox-1.0.1.zip) or [build it locally](#build-and-verify-offline).
2. Open **Settings → Plugins → ⚙ → Install Plugin from Disk**. Select the ZIP as it is. Follow any restart prompt.
3. Open a trusted Git project. Open **Tools** or use **Find Action** and search for **Code Diff Inbox**.

If your repository uses `origin/main`, choose it under **Settings → Tools → Code Diff Inbox**. The default is the local `origin/master` tracking ref, falling back to local `master`. You can also specify `main` or a full ref such as `refs/remotes/upstream/main`.

## When the remote base changes

Opening a new review or clicking **Refresh to Latest** checks the configured base with `git ls-remote`. The check reads the remote branch tip without fetching objects or changing local refs. Switching back to an open tab keeps its snapshot. Turn off **Check the remote base when opening or refreshing a review** in the settings above for local-only reviews.

If the local base is behind, or the tips differ and Git cannot establish ancestry, choose how to proceed.

- **Sync and Compare** runs IDEA’s **Update Project** (⌘T on macOS) with your usual settings. This may save documents and update checked-out branches and files across project roots. After the update, the plugin checks the base and calculates a fresh diff. If the local base branch stayed put, the comparison can use the updated tracking ref after verifying it. The plugin never switches branches or resets them.
- **Use Local** compares the current local base and HEAD without updating. This option is also available while a slow check is running. Either choice starts a fresh comparison, bypassing saved commit IDs.

If the check fails or the update does not bring in the expected base, the viewer reports it and uses local data. The check is non-interactive. Remotes requiring a login prompt or a credential helper may be unavailable. You can update through IDEA and refresh the review.

## Shortcuts

| Action | macOS | Windows and Linux |
|---|---|---|
| Committed Diff | `⌃⌥⌘D` | `Ctrl+Alt+Shift+R` then `D` |
| Disk Snapshot Diff | `⌃⌥⌘S` | `Ctrl+Alt+Shift+R` then `S` |
| Review Another Worktree | `⌃⌥⌘W` | `Ctrl+Alt+Shift+R` then `W` |
| Next / previous difference | `F7` / `Shift+F7` | `F7` / `Shift+F7` |
| Go to Source from the diff or file tree | `F4` or `⌘↓` | `F4` |

In 1.0.1, **F7** and **Shift+F7** move the caret to the next or previous change. At a file boundary they continue to the next or previous file in the filtered list. On a Mac with media keys, hold **Fn** as well. These shortcuts follow **Next Difference** and **Previous Difference** in the IDE keymap.

Release the first combination before pressing the final letter of a two-step shortcut. View the active shortcuts in the plugin settings and reassign them in **Settings → Keymap**. To assign a shortcut for marking files, search for **Code Diff Inbox · Mark File as Reviewed** in Keymap. If a project has multiple repositories, select a file in the target repository or use the repository chooser.

### What each review includes

Both views start at the merge base of the selected branch and the base ref. You see the net change on your branch, including work already pushed.

| What you want to see | What to open |
|---|---|
| Changes committed on the branch | **Committed Diff** pins the current HEAD. |
| The result saved on disk | **Disk Snapshot Diff** includes committed, staged and unstaged changes, plus new files Git doesn't ignore. If you edit a file after staging it, the saved file wins. Unsaved editor buffers stay untouched. |
| Another agent's work | **Review Another Worktree** searches by branch, path or commit ID. Click or press Enter for commits. Hold Shift while clicking or pressing Enter for the disk view. |

The other worktree stays outside the project model. The mode selector and the two diff shortcuts keep targeting the worktree you're reading. Use the chooser to return to the project worktree. Running the same action again brings back the existing tab.

### Reading and navigation

- **Find a file.** Filter by filename, old or new path, or dotted package name. Previous and next respect the filter. Use the arrow keys and Enter in the search box. Escape clears it.
- **Find text.** Press `⌘F` or `Ctrl+F` in the diff. Paste, cut, delete and undo work in the search field. When space is tight, the search controls move below the field.
- **Go to Source.** Put the caret on a line and click the pencil to the right of the review check mark, or use the IDE's **Edit Source** shortcut. You can also double-click a file in the tree, or right-click a file, the current filename or the diff. IDEA opens the live file in the reviewed worktree, including any unsaved edits. A jump from an old or deleted line uses the closest corresponding line when possible. If the file has changed, nearby text helps locate the line. Deleted files, links and submodules have no jump target.
- **Make room for code.** Hide the sidebar with the button before the file counter. Switch between a compact tree and a flat list, search the diff, expand unchanged sections or compare side by side. Soft wraps apply to the current review tab.
- **Copy a path.** Right-click a file in the list or the current filename. Renamed files offer both repository-relative paths.
- **Resume a review.** Reopening a committed review reuses the saved revisions if available. Reopening a disk review captures the current files and tries to match the saved position. Review marks belong to a worktree, branch, base ref and mode. A file without a reliable content identity cannot be marked.

## Read-only by design

The viewer uses independent, read-only documents. There are no editable project files behind the diff. Marking a file changes only the local review history. You can erase that history across projects in **Settings → Tools → Code Diff Inbox**.

Local Git queries use a separate index path, no optional locks and no lazy object downloads. The plugin reads index metadata directly. It never invokes external diff tools, text conversion, LFS or custom working-tree filters. No additional JVM, daemon or account is required.

- Working-file snapshots share a **32 MiB** budget across projects. Each text side is limited to **2 MiB**. Binary files, large files, links, submodule pointers and unsupported encodings show summaries.
- Disk capture rechecks the file inventory, metadata, index and HEAD. If they move, it retries once. A filesystem being edited by other processes cannot be frozen atomically. Missing content is reported without silently substituting later file contents.
- Use a trusted Git executable, local filesystems and UTF-8 paths and text. If a sparse checkout omits an index-only `.gitignore`, untracked files in the affected directory are withheld with a warning.

See [data storage and privacy](PRIVACY.md) and the [test report and known limits](docs/TEST_REPORT.md). The current desktop validation covers macOS on Apple Silicon. Windows and Linux still need native desktop testing.

## Build and verify offline

Use Python 3.9+ and an installed 263-series IntelliJ IDEA distribution matching the minimum build above. The build uses the Python standard library, the bundled JetBrains Runtime, the bundled Kotlin compiler and the IDE’s VCS modules. If discovery fails, set `IDEA_HOME` to your installation directory. On macOS the app bundle and its `Contents` directory both work. On Windows, substitute `py -3` for `python3` if needed.

Run these commands in the repository root.

```sh
python3 build.py build
python3 build.py test
python3 build.py bench
```

The installable file is `dist/CodeDiffInbox-1.0.1.zip`. It contains one production JAR and includes the license. Temporary compiler output and test repositories are removed on exit. Archive timestamps, modes and entry order are fixed for reproducibility. See the [tested toolchain](docs/TEST_REPORT.md) for exact versions.

For the offline compatibility check, provide a local copy of [JetBrains Plugin Verifier CLI 1.411](https://repo.maven.apache.org/maven2/org/jetbrains/intellij/plugins/verifier-cli/1.411/verifier-cli-1.411-all.jar). The build checks its pinned SHA-256 before running it.

```sh
python3 build.py verify --verifier /path/to/verifier-cli-1.411-all.jar
```

<details>
<summary>Run the IDE tests, take screenshots and test foreground switching</summary>

The GUI checks launch a disposable IDEA instance with separate user, configuration, system and plugin directories. The verifier and GUI checks rebuild the plugin and reject a missing or stale ZIP. All automated Git writes are confined to generated repositories. On Windows, the symlink tests require permission to create symbolic links.

```sh
python3 build.py ide-test --reopen
python3 build.py ide-test --english --reopen
python3 build.py ide-bench
```

Add `--screenshots` followed by a new directory to export images of the synthetic project. Without `--focus`, the probe simulates focus loss and forces a scroll reset to test recovery.

On an unlocked macOS desktop with the Apple command line tools, the following test briefly takes the foreground. It sends fractional scroll events to a read-only viewer, switches to a temporary app and back 20 times, then switches between two actual IDEA project windows 20 times. It checks both the caret and the viewport.

```sh
python3 build.py ide-test --focus --reopen
```

</details>

## Source guide

| Path | What to look for |
|---|---|
| `src/main/kotlin/dev/codediffinbox/git` | Read-only Git queries, index parsing, immutable snapshots and memory limits |
| `src/main/kotlin/dev/codediffinbox/core` | Matching line context across refreshes |
| `src/main/kotlin/dev/codediffinbox/ui` | Actions, worktree chooser, native diff, file tree, marks and viewport tracking |
| `src/main/resources` | Plugin descriptor, English and Chinese text, light and dark SVG icons |
| `src/test` | Isolated Git regression tests and backend benchmarks |
| `src/ideTest` and `tests` | IDE test probe, synthetic projects and the optional macOS foreground helper |
| [`openidea/`](openidea/README.md) | OpenIDEA plugin, local package builder and host tests |

## License

Code Diff Inbox is free to download and source-available under [MIT + NO CLAUDE (MITNC-1.0)](LICENSE) (`LicenseRef-MITNC-1.0`). See Section 2 for exclusions and the [upstream release](https://github.com/the-shop/mitnc/releases/tag/v1.0) for the frozen license text. The JAR includes the same license as this project in `META-INF/LICENSE`.
