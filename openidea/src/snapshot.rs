//! A review is a set of immutable object IDs plus copies of the files for
//! which Git reports a working-tree side. Previews never consult a live file.
use crate::git::{Base, Git, SIDE_LIMIT, Worktree, check_path, nonzero, oid};
use crate::{Result, fingerprint};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::rc::Rc;

pub const MEMORY_LIMIT: usize = 32 * 1024 * 1024;
const MAX_FILES: usize = 5000;

#[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Mode {
    Committed,
    Disk,
}

impl Mode {
    pub fn name(self) -> &'static str {
        match self {
            Self::Committed => "committed",
            Self::Disk => "disk",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum Content {
    Blob(String),
    Frozen(Rc<str>),
    Summary(&'static str),
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct Side {
    mode: String,
    id: String,
    content: Content,
}

fn regular(mode: &str) -> bool {
    matches!(mode, "100644" | "100755")
}

impl Side {
    fn object(mode: &str, id: &str) -> Option<Self> {
        if mode == "000000" {
            return None;
        }
        let content = match mode {
            "120000" => Content::Summary("Symbolic link. Target not opened."),
            "160000" => Content::Summary("Submodule pointer."),
            _ if regular(mode) && nonzero(id) => Content::Blob(id.to_owned()),
            _ => Content::Summary("No text preview available."),
        };
        Some(Self {
            mode: mode.into(),
            id: id.into(),
            content,
        })
    }

    fn text(&self, git: &Git<'_>) -> Result<String> {
        match &self.content {
            Content::Blob(oid) => git.blob(oid),
            Content::Frozen(value) => Ok(value.to_string()),
            Content::Summary(message) => Err((*message).into()),
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Change {
    pub path: String,
    pub previous: Option<String>,
    pub status: &'static str,
    left: Option<Side>,
    right: Option<Side>,
}

impl Change {
    pub fn identity(&self) -> String {
        let side = |s: &Option<Side>| {
            s.as_ref()
                .map(|s| format!("{}:{}", s.mode, s.id))
                .unwrap_or_default()
        };
        fingerprint(&[
            &self.path,
            self.previous.as_deref().unwrap_or(""),
            &side(&self.left),
            &side(&self.right),
        ])
    }

    pub fn can_mark(&self) -> bool {
        self.left.iter().chain(&self.right).all(|s| nonzero(&s.id))
    }

    pub fn has_source(&self) -> bool {
        self.right.as_ref().is_some_and(|s| regular(&s.mode))
    }

    pub fn preview(&self, git: &Git<'_>) -> Result<(Option<String>, Option<String>)> {
        let left = self.left.as_ref().map(|s| s.text(git)).transpose()?;
        let right = self.right.as_ref().map(|s| s.text(git)).transpose()?;
        Ok((left, right))
    }
}

#[derive(Debug)]
pub struct Snapshot {
    pub tree: Worktree,
    pub base: Base,
    pub start: String,
    pub mode: Mode,
    pub changes: Vec<Change>,
    pub bytes: usize,
}

fn parse_raw(raw: &str) -> Result<BTreeMap<String, Change>> {
    const BAD: &str = "Unrecognized Git diff record.";
    let mut fields = raw.split_terminator('\0');
    let mut changes = BTreeMap::new();
    while let Some(header) = fields.next() {
        let mut parts = header.strip_prefix(':').ok_or(BAD)?.split(' ');
        let [
            Some(before),
            Some(after),
            Some(old_id),
            Some(new_id),
            Some(kind),
        ] = std::array::from_fn(|_| parts.next())
        else {
            return Err(BAD.into());
        };
        if !oid(old_id) || !oid(new_id) || parts.next().is_some() {
            return Err(BAD.into());
        }
        let status = match kind.as_bytes().first() {
            Some(b'A') => "added",
            Some(b'D') => "deleted",
            Some(b'M') => "modified",
            Some(b'T') => "type-changed",
            Some(b'R') => "renamed",
            Some(b'C') => "copied",
            Some(b'U') => "conflicted",
            _ => return Err(BAD.into()),
        };
        let path = fields.next().ok_or(BAD)?;
        check_path(path)?;
        let (previous, path) = if matches!(status, "renamed" | "copied") {
            let new_path = fields.next().ok_or(BAD)?;
            check_path(new_path)?;
            (Some(path.into()), new_path)
        } else {
            (None, path)
        };
        let entry = Change {
            path: path.into(),
            previous,
            status,
            left: Side::object(before, old_id),
            right: Side::object(after, new_id),
        };
        changes.insert(path.into(), entry);
    }
    Ok(changes)
}

fn inventory(git: &Git<'_>, start: &str, head: Option<&str>) -> Result<BTreeMap<String, Change>> {
    let mut args = vec![
        "diff",
        "--raw",
        "-z",
        "--no-abbrev",
        "--no-ext-diff",
        "--no-textconv",
        "--no-color",
        "--find-renames",
        "--ignore-submodules=dirty",
        start,
    ];
    args.extend(head);
    args.push("--");
    let mut changes = parse_raw(&git.read(&args)?)?;
    if head.is_none() {
        let others = git.read(&["ls-files", "--others", "--exclude-standard", "-z", "--"])?;
        for path in others.split_terminator('\0') {
            // Git reports an untracked embedded repository as a directory.
            if path.ends_with('/') {
                continue;
            }
            check_path(path)?;
            let c = changes.entry(path.into()).or_insert_with(|| Change {
                path: path.into(),
                previous: None,
                status: "untracked",
                left: None,
                right: None,
            });
            // A staged deletion followed by a new saved file at the same path
            // is one comparison against the original blob.
            if c.left.is_some() {
                c.status = "modified";
            }
            c.right = Side::object("100644", "");
        }
        let conflicts = git.read(&["ls-files", "--unmerged", "-z", "--"])?;
        for record in conflicts.split_terminator('\0') {
            let (_, path) = record.split_once('\t').ok_or("Invalid unmerged entry.")?;
            if let Some(change) = changes.get_mut(path) {
                change.status = "conflicted";
            }
        }
    }
    if changes.len() > MAX_FILES {
        return Err("More than 5,000 changed files. Choose a closer base branch.".into());
    }
    Ok(changes)
}

/// For a dirty or untracked path reported by Git, ask *that same worktree's*
/// Git to compare it to the empty side. This also works in linked worktrees
/// outside the IDE project. No shell, general file-reader executable, new
/// index, or temporary object is required. Only accept a single addition.
fn read_saved(git: &Git<'_>, path: &str) -> Result<Side> {
    check_path(path)?;
    let output = git.output(
        &[
            "diff",
            "--no-index",
            "--patch-with-raw",
            "--no-abbrev",
            "-z",
            "--no-ext-diff",
            "--no-textconv",
            "--no-color",
            "--no-renames",
            "--full-index",
            "--no-prefix",
            "--output-indicator-new=+",
            "--",
            "/dev/null",
            &format!("./{path}"),
        ],
        &[1, 128],
    )?;
    // A symlink to a directory can make --no-index pair /dev/null with
    // <link>/null. Reject that answer even when such a file exists.
    let mut fields = output.stdout.splitn(4, '\0');
    if fields.next().is_some_and(|f| f.starts_with(":000000 "))
        && fields.next().and_then(|f| f.strip_prefix("./")) == Some(path)
        && fields.next() == Some("")
    {
        return parse_addition(fields.next().ok_or("Incomplete Git response.")?);
    }
    Ok(Side {
        mode: "unknown".into(),
        id: String::new(),
        content: Content::Summary("Git could not capture a regular file. Refresh to retry."),
    })
}

fn parse_addition(patch: &str) -> Result<Side> {
    const BAD: &str = "Working file changed or Git could not read it. Refresh the review.";
    let mut lines = patch.split_inclusive('\n');
    lines
        .next()
        .filter(|s| s.starts_with("diff --git "))
        .ok_or(BAD)?;
    let mode = lines
        .next()
        .and_then(|s| s.strip_prefix("new file mode "))
        .ok_or(BAD)?
        .trim_end();
    let (empty, id) = lines
        .next()
        .and_then(|s| s.strip_prefix("index "))
        .and_then(|s| s.trim_end().split_once(".."))
        .ok_or(BAD)?;
    if !oid(empty) || nonzero(empty) || !nonzero(id) {
        return Err(BAD.into());
    }
    let mut side = Side::object(mode, id).ok_or(BAD)?;
    if !regular(mode) {
        return Ok(side);
    }
    let mut text = String::new();
    if let Some(header) = lines.next() {
        if header != "--- /dev/null\n" {
            if lines.next().is_some() {
                return Err(BAD.into());
            }
            side.content = Content::Summary("Binary or oversized file.");
            return Ok(side);
        }
        lines.next().filter(|s| s.starts_with("+++ ")).ok_or(BAD)?;
        lines
            .next()
            .filter(|s| s.starts_with("@@ -0,0 +1"))
            .ok_or(BAD)?;
        let mut missing_newline = false;
        for line in lines {
            if missing_newline {
                return Err(BAD.into());
            }
            if let Some(data) = line.strip_prefix('+') {
                text.push_str(data);
            } else if line.starts_with("\\ ") && text.ends_with('\n') {
                text.pop();
                missing_newline = true;
            } else {
                return Err(BAD.into());
            }
        }
    }
    side.content = if text.contains(['\0', '\u{fffd}']) {
        Content::Summary("Binary or non-UTF-8 file.")
    } else if text.len() > SIDE_LIMIT {
        Content::Summary("File exceeds the 2 MiB preview limit.")
    } else {
        Content::Frozen(text.into())
    };
    Ok(side)
}

fn mutable_paths(raw: &BTreeMap<String, Change>) -> Vec<&str> {
    raw.iter()
        .filter_map(|(path, change)| {
            change
                .right
                .as_ref()
                .filter(|s| regular(&s.mode) && !nonzero(&s.id))
                .map(|_| path.as_str())
        })
        .collect()
}

impl Snapshot {
    pub fn capture(
        git: &Git<'_>,
        tree: Worktree,
        base: Base,
        mode: Mode,
        budget: usize,
    ) -> Result<Self> {
        let start = git.merge_base(&base.oid, &tree.head)?;
        if mode == Mode::Committed {
            let changes = inventory(git, &start, Some(&tree.head))?
                .into_values()
                .collect();
            return Ok(Self {
                tree,
                base,
                start,
                mode,
                changes,
                bytes: 0,
            });
        }
        // Compare the inventory twice, including object ids. Re-read every
        // mutable side because an edit need not change its raw status or size.
        for _ in 0..2 {
            if git.head()? != tree.head {
                break;
            }
            let raw = inventory(git, &start, None)?;
            let mut changes = raw.clone();
            let pending = mutable_paths(&raw);
            let mut bytes = 0;
            for (i, &path) in pending.iter().enumerate() {
                git.progress(i, 2 * pending.len())?;
                let saved = read_saved(git, path)?;
                if let Content::Frozen(text) = &saved.content {
                    bytes += text.len();
                    if bytes > budget {
                        return Err("Disk snapshot exceeds the memory budget. Close other disk reviews or use Committed Diff.".into());
                    }
                }
                let file = changes.get_mut(path).expect("path from the same inventory");
                file.right = Some(saved);
            }
            if raw != inventory(git, &start, None)? {
                continue;
            }
            let mut stable = true;
            for (i, &path) in pending.iter().enumerate() {
                git.progress(pending.len() + i, 2 * pending.len())?;
                let again = read_saved(git, path)?;
                if Some(&again) != changes[path].right.as_ref() {
                    stable = false;
                    break;
                }
            }
            if !stable || git.head()? != tree.head {
                continue;
            }
            // Recreating a staged deletion with identical bytes cancels it.
            changes.retain(|_, c| {
                c.previous.is_some()
                    || c.status == "conflicted"
                    || c.left
                        .as_ref()
                        .zip(c.right.as_ref())
                        .is_none_or(|(a, b)| a.mode != b.mode || a.id != b.id)
            });
            return Ok(Self {
                tree,
                base,
                start,
                mode,
                changes: changes.into_values().collect(),
                bytes,
            });
        }
        Err("The worktree changed during capture. Refresh when the writer pauses.".into())
    }
}
