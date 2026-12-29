//! The only process entry point. Neither settings nor web messages are command
//! lines. Roots come from OpenIDEA or Git's worktree list, revisions from Git.
use crate::{Error, Result};
use openidea_plugin::{ProcessOutput, Project, Task, host};
use std::collections::BTreeSet;

pub const SIDE_LIMIT: usize = 2 * 1024 * 1024;
const OUTPUT_LIMIT: u32 = 8 * 1024 * 1024;

pub trait Runner {
    fn run(&self, command: &host::Command) -> Result<ProcessOutput>;
    fn progress(&self, _done: usize, _total: usize) -> Result<()> {
        Ok(())
    }
}

pub struct Local<'a> {
    pub project: &'a Project,
    pub task: Option<&'a Task>,
}

impl Runner for Local<'_> {
    fn run(&self, command: &host::Command) -> Result<ProcessOutput> {
        if self.task.is_some_and(Task::is_cancelled) {
            return Err(Error::Cancelled);
        }
        // Leave the host time to deliver an error instead of losing all tabs
        // if a long-running capture approaches its hard execution deadline.
        if host::call_budget().interrupt_ms < 350 {
            return Err("Git is taking too long. Retry or choose a closer base branch.".into());
        }
        let options = host::ProcessOptions {
            max_output_bytes: Some(OUTPUT_LIMIT),
            ..Default::default()
        };
        host::run_captured(command, Some(self.project), None, Some(options))
    }

    fn progress(&self, done: usize, total: usize) -> Result<()> {
        if let Some(t) = self.task {
            if t.is_cancelled() {
                return Err(Error::Cancelled);
            }
            t.report(done as u32, Some(total as u32), None);
        }
        Ok(())
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Worktree {
    pub path: String,
    pub branch: String,
    pub head: String,
}

impl Worktree {
    pub fn label(&self) -> &str {
        if self.branch.is_empty() {
            &self.head[..10]
        } else {
            &self.branch
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Base {
    pub name: String,
    pub oid: String,
}

pub fn oid(s: &str) -> bool {
    matches!(s.len(), 40 | 64) && s.bytes().all(|c| c.is_ascii_hexdigit())
}

pub fn nonzero(s: &str) -> bool {
    oid(s) && s.bytes().any(|c| c != b'0')
}

/// Fail closed on a lossy path conversion by the process API. Never feed a
/// display string or filesystem path from a web page back to Git.
pub fn check_path(path: &str) -> Result<()> {
    if path.contains('\u{fffd}')
        || path
            .split('/')
            .any(|p| p.is_empty() || matches!(p, "." | "..") || p.eq_ignore_ascii_case(".git"))
    {
        return Err("Unsupported Git path. Use UTF-8 filenames.".into());
    }
    Ok(())
}

pub fn same_root(a: &str, b: &str) -> bool {
    a == b
        || (a.as_bytes().get(1) == Some(&b':')
            && a.replace('\\', "/")
                .eq_ignore_ascii_case(&b.replace('\\', "/")))
}

pub struct Git<'a> {
    backend: &'a dyn Runner,
    command: host::Command,
}

impl<'a> Git<'a> {
    pub fn new(backend: &'a dyn Runner, root: &str) -> Self {
        let command = host::Command::new("git").args([
            "--no-pager",
            "--no-optional-locks",
            "--no-lazy-fetch",
            "--no-replace-objects",
            "--literal-pathspecs",
            "-C",
            root,
            "-c",
            "core.fsmonitor=false",
            "-c",
            "core.hooksPath=/dev/null",
            "-c",
            "maintenance.auto=false",
            "-c",
            "gc.auto=0",
            "-c",
            "core.untrackedCache=false",
            "-c",
            "core.quotePath=false",
            "-c",
            "core.autocrlf=false",
            "-c",
            "core.safecrlf=false",
            "-c",
            "core.bigFileThreshold=2m",
            "-c",
            "diff.submodule=short",
            "-c",
            "color.ui=false",
            "-c",
            "log.showSignature=false",
            "-c",
            "submodule.recurse=false",
        ]);
        Self { backend, command }
    }

    pub fn progress(&self, done: usize, total: usize) -> Result<()> {
        self.backend.progress(done, total)
    }

    pub fn output(&self, args: &[&str], ok: &[i32]) -> Result<ProcessOutput> {
        let out = self.backend.run(&self.command.clone().args(args))?;
        if out.status.is_some_and(|code| ok.contains(&code)) {
            return Ok(out);
        }
        let detail: String = out.stderr.trim().chars().take(320).collect();
        if detail.contains("--no-lazy-fetch") {
            return Err("Code Diff Inbox requires Git 2.45 or newer.".into());
        }
        Err(format!("git {} failed. {detail}", args[0]).into())
    }

    pub fn read(&self, args: &[&str]) -> Result<String> {
        Ok(self.output(args, &[0])?.stdout)
    }

    /// Git can run clean/process drivers while checking the working tree,
    /// even with --no-textconv. Disable all configured drivers, including LFS.
    pub fn without_filters(mut self) -> Result<Self> {
        let out = self.output(
            &[
                "config",
                "--null",
                "--name-only",
                "--get-regexp",
                r"^filter\..*\.(clean|process|required)$",
            ],
            &[0, 1],
        )?;
        let mut drivers = BTreeSet::new();
        for name in out.stdout.split_terminator('\0') {
            let (prefix, _) = name
                .rsplit_once('.')
                .ok_or("Invalid Git filter configuration.")?;
            if !prefix.starts_with("filter.") || prefix.contains(['=', '\n', '\r', '\u{fffd}']) {
                return Err("Unsupported Git filter name.".into());
            }
            drivers.insert(prefix);
        }
        for prefix in drivers {
            for option in ["clean=", "process=", "required=false"] {
                self.command = self.command.arg("-c").arg(&format!("{prefix}.{option}"));
            }
        }
        Ok(self)
    }

    pub fn root(&self) -> Result<String> {
        let raw = self.read(&["rev-parse", "--show-toplevel"])?;
        let root = raw.strip_suffix('\n').unwrap_or(&raw);
        if root.is_empty() || root.contains(['\n', '\r', '\u{fffd}']) {
            return Err("Unsupported working tree root.".into());
        }
        Ok(root.to_owned())
    }

    pub fn worktrees(&self) -> Result<Vec<Worktree>> {
        let list = self.read(&["worktree", "list", "--porcelain", "-z"])?;
        let mut trees = Vec::new();
        for block in list.split("\0\0") {
            let mut path = "";
            let mut branch = "";
            let mut head = "";
            let mut skip = false;
            for line in block.split('\0') {
                if let Some(value) = line.strip_prefix("worktree ") {
                    path = value;
                } else if let Some(value) = line.strip_prefix("branch refs/heads/") {
                    branch = value;
                } else if let Some(value) = line.strip_prefix("HEAD ") {
                    head = value;
                } else if line == "bare" || line.starts_with("prunable") {
                    skip = true;
                }
            }
            if !skip
                && !path.is_empty()
                && nonzero(head)
                && !path.contains(['\r', '\n', '\u{fffd}'])
                && !branch.contains('\u{fffd}')
            {
                trees.push(Worktree {
                    path: path.into(),
                    branch: branch.into(),
                    head: head.into(),
                });
            }
        }
        Ok(trees)
    }

    pub fn head(&self) -> Result<String> {
        let id = self.read(&["rev-parse", "--verify", "--end-of-options", "HEAD^{commit}"])?;
        if !nonzero(id.trim()) {
            return Err("No commit in this working tree.".into());
        }
        Ok(id.trim().to_owned())
    }

    /// Resolve exact branch names locally. Never interpret arbitrary revision
    /// expressions, option names, reflog selectors, or a remote URL as a base.
    pub fn resolve(&self, setting: &str) -> Result<Base> {
        let setting = setting.trim();
        let names = if setting.is_empty() || setting == "auto" {
            vec![
                "refs/remotes/origin/HEAD".to_string(),
                "refs/remotes/origin/master".into(),
                "refs/heads/master".into(),
                "refs/remotes/origin/main".into(),
                "refs/heads/main".into(),
            ]
        } else {
            if setting.starts_with('-')
                || setting.contains("..")
                || setting.contains("@{")
                || setting
                    .chars()
                    .any(|c| c.is_control() || " ~^:?*[\\".contains(c))
            {
                return Err(
                    "Use a branch such as origin/main or main in Code Diff Inbox settings.".into(),
                );
            }
            if setting.starts_with("refs/") {
                if !setting.starts_with("refs/heads/") && !setting.starts_with("refs/remotes/") {
                    return Err("Only local and remote-tracking branches are supported.".into());
                }
                vec![setting.to_owned()]
            } else {
                vec![
                    format!("refs/remotes/{setting}"),
                    format!("refs/heads/{setting}"),
                ]
            }
        };
        let mut args = vec![
            "for-each-ref",
            "--format=%(refname)%00%(objectname)%00%(symref)",
            "--",
        ];
        args.extend(names.iter().map(String::as_str));
        let refs = self.read(&args)?;
        for name in &names {
            for line in refs.lines() {
                let mut fields = line.split('\0');
                if fields.next() != Some(name) {
                    continue;
                }
                let id = fields
                    .next()
                    .filter(|s| nonzero(s))
                    .ok_or("Invalid Git object ID.")?;
                let referent = fields.next().filter(|s| !s.is_empty()).unwrap_or(name);
                return Ok(Base {
                    name: referent.into(),
                    oid: id.into(),
                });
            }
        }
        Err(format!("Base branch “{setting}” not found locally. Choose a branch in Settings → Tools → Code Diff Inbox.").into())
    }

    pub fn merge_base(&self, base: &str, head: &str) -> Result<String> {
        if !nonzero(base) || !nonzero(head) {
            return Err("Invalid Git commit.".into());
        }
        let id = self.output(&["merge-base", base, head], &[0, 1])?.stdout;
        if !nonzero(id.trim()) {
            return Err("No common commit. Check the base branch and shallow history.".into());
        }
        Ok(id.trim().into())
    }

    pub fn blob(&self, id: &str) -> Result<String> {
        if !nonzero(id) {
            return Err("Invalid blob ID.".into());
        }
        let size: usize = self
            .read(&["cat-file", "-s", id])?
            .trim()
            .parse()
            .map_err(|_| "Unable to read the blob size.")?;
        if size > SIDE_LIMIT {
            return Err("File exceeds the 2 MiB preview limit.".into());
        }
        let data = self.read(&["cat-file", "blob", id])?;
        if data.len() != size || data.contains(['\0', '\u{fffd}']) {
            return Err("Binary or non-UTF-8 file.".into());
        }
        Ok(data)
    }
}
