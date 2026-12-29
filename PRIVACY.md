# Code Diff Inbox · Privacy and data handling

The [OpenIDEA edition](openidea/README.md#permissions-and-privacy) compares local Git data and keeps separate review history in OpenIDEA plugin storage. It does not check remote refs. The rest of this document covers IntelliJ IDEA.

[OpenIDEA 版](openidea/README.md#中文使用说明)只比较本地 Git 数据，审查历史独立保存在 OpenIDEA 插件存储中，不检查远端引用。下文介绍 IntelliJ IDEA 版。

Code Diff Inbox 1.0.1 builds diffs locally. It reads changes from Git regardless of who or what wrote them. It does not connect to coding agents, request model credentials or query agent chat histories. Any chat transcript saved in the working tree is handled like other files. The plugin has no account, telemetry client, analytics service, server or update endpoint. It does not send source files, paths, branch names, diffs or reading data to the publisher. IDE updates, operating system services and unrelated plugins have their own behavior.

## Remote checks and project updates

Opening a new review or refreshing one in a trusted project checks the base branch with `git ls-remote` by default. The configured Git host can see the connection, repository, requested ref and any authentication information used by the transport. The query can use your SSH agent. It disables interactive login and Git credential helpers, does not upload working files, fetch objects or write local refs, and does not run on a timer. To avoid these checks, clear **Check the remote base when opening or refreshing a review** under **Settings → Tools → Code Diff Inbox**.

**Use Local** skips the update. **Sync and Compare** explicitly starts the IDE's **Update Project** action. IDEA handles authentication, remote access and changes to checked-out files, refs and history according to its project-wide settings. It can save open documents. These operations fall outside the read-only snapshot viewer.

## What the plugin reads

On an explicit review action the plugin resolves the selected repository, reads local Git metadata and objects, and lists linked worktrees when requested. Disk mode inspects saved files and selected system, global and repository Git settings for ignore rules, case sensitivity, executable bits, symbolic links and line endings. It does not save unsaved documents or open linked worktrees as projects.

When you use **Go to Source**, the plugin asks IDEA to open the live file in the reviewed worktree. To find the corresponding line, it may read the current editor document, including unsaved edits. This text stays out of review history. IDEA handles the source tab, editing and recent files as usual.

When you explicitly choose a copy action, the selected text or relative path goes to the system clipboard. The plugin invokes a local Git executable using fixed argument lists. It excludes optional index locks, lazy object fetching, hooks, external diff tools, text conversion and automatic maintenance. It never asks Git to compute a filtered worktree diff. It reads the real index directly and points Git processes at an unused index path. This avoids the shared-index timestamp update that can accompany otherwise read-only split-index commands.

## What persists

The plugin keeps its own preferences in `options/codeDiffInboxProgress.xml` under the IDE configuration directory. Settings roaming and export are disabled for this component. The stored information can include the configured base ref, file-list mode, hashed session and worktree identifiers, fixed commit IDs, relative file paths, diff layout, line and pixel offsets, folding positions and truncated hashes of nearby lines. Explicit review marks store hashes of the relative path, change type, file modes and Git or snapshot object IDs. They do not store a copy of the diff. Relative paths and ref names can reveal project structure. Hashes are matching aids and do not provide encryption.

On disk the history is limited to 24 recent review sessions, 24 recent file positions and up to 2,048 manual marks per session, and 32 worktree selections. An open tab can retain up to 256 recent file positions in memory. Review text and unsaved editor buffers are excluded from the progress file. Working-file snapshots are held in process memory and released on close or replacement. The 32 MiB shared budget accounts for retained raw working-file bytes. It excludes IDE editors, syntax highlighting, Git output and temporary comparison structures.

In **Settings → Tools → Code Diff Inbox**, select **Clear review history for all projects on Apply** and apply the change to erase saved positions, review marks and worktree choices. Reset or cancel before applying to leave the records intact. The base ref and file-list preference stay in place. Reset the base field separately if desired. The host IDE controls when changed configuration is flushed to disk.

## Scope

Use trusted projects, remotes and a trusted local Git binary. The plugin does not control an independent editor, shell command, filesystem provider or another plugin. Reading files on a network-mounted filesystem can involve the filesystem provider. Snapshot capture accesses code, the Git index, refs and history in read-only mode. As with other local file readers, the operating system may update access times.

## 中文摘要

在受信任的项目中新建或刷新审查时，默认会通过 `git ls-remote` 查询基准分支。仓库所在的 Git 服务可以看到连接、仓库、所请求的引用和传输时使用的认证信息。检查可使用 SSH 代理，禁用交互式登录及 Git 凭据助手，不上传工作文件，不下载提交对象，不改写本地引用，也不会定时轮询。在「设置 → 工具 → Code Diff Inbox」可取消勾选「打开或刷新审查时检查远端基准」。

选择「按本地比较」会跳过更新。只有选择「同步并比较」，插件才会调用 IDEA 的「更新项目」。该操作由 IDEA 处理认证和网络访问，可能保存打开的文档，按项目设置更新多个仓库的文件、引用和提交历史。审查快照本身始终只读。

使用「跳转到源文件」时，插件会让 IDEA 打开正在审查的工作树中的实际文件。为定位对应行，插件可能读取编辑器里的当前内容，包括未保存的修改。这些内容不会写入审查历史。源文件标签、编辑和最近打开的文件由 IDEA 管理。

Code Diff Inbox 在本地读取 Git 数据，不连接 AI 助手，不查询助手的对话历史，也不索取模型密钥。若对话已另存为工作树内的文件，插件会将其与其他文件同样处理。插件无账号、遥测或业务数据上传。主动选择复制时，选中的文本或相对路径会进入系统剪贴板。仅在用户触发时查询本地 Git 和文件。磁盘快照正文只保留在内存中。插件自己的配置文件 `options/codeDiffInboxProgress.xml` 可能保存基准引用、提交号、相对路径、位置、折叠状态、用于定位的行摘要及已审变更的指纹。相对路径可能透露目录结构。该配置关闭了漫游和导出。

要清除记录，进入「设置 → 工具 → Code Diff Inbox」，勾选「应用时清除所有项目的审查历史」并应用。此操作会同时清除已审标记、位置和工作树选择。如需同时清除自定义基准，请把基准字段置空并应用。宿主 IDE、系统、其他插件或网络挂载文件系统的行为由各自控制。
