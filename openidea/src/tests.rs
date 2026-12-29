use crate::git::{Git, Runner, Worktree, same_root};
use crate::snapshot::{Change, MEMORY_LIMIT, Mode, Snapshot};
use crate::{Error, Result};
use openidea_plugin::{ProcessOutput, host};
use std::cell::Cell;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, Output};

fn git_at(dir: &Path, args: &[&str]) -> Command {
    let mut command = Command::new("git");
    command
        .current_dir(dir)
        .args(args)
        .env(
            "GIT_CONFIG_GLOBAL",
            if cfg!(windows) { "NUL" } else { "/dev/null" },
        )
        .env("GIT_CONFIG_NOSYSTEM", "1")
        .env("GIT_TERMINAL_PROMPT", "0")
        .env_remove("GIT_DIR")
        .env_remove("GIT_WORK_TREE")
        .env_remove("GIT_INDEX_FILE");
    command
}

fn checked(output: Output) -> String {
    assert!(
        output.status.success(),
        "git failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    String::from_utf8(output.stdout).unwrap()
}

struct Repo {
    _tmp: tempfile::TempDir,
    root: PathBuf,
    mutate: Cell<bool>,
}

impl Repo {
    fn new() -> Self {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path().canonicalize().unwrap().join("inbox test");
        fs::create_dir(&root).unwrap();
        let repo = Self {
            _tmp: tmp,
            root,
            mutate: Cell::new(false),
        };
        repo.cmd(&["init", "-q", "-b", "main"]);
        repo.cmd(&["config", "user.name", "Tests"]);
        repo.cmd(&["config", "user.email", "tests@example.invalid"]);
        repo.cmd(&["config", "core.autocrlf", "false"]);
        repo.write("src/a.txt", "original\n");
        repo.write("src/delete.txt", "deleted\n");
        repo.write(".gitignore", "*.ignored\n");
        repo.commit("base");
        repo.cmd(&["switch", "-qc", "feature"]);
        repo
    }
    fn cmd(&self, args: &[&str]) -> String {
        checked(git_at(&self.root, args).output().unwrap())
    }
    fn write(&self, path: &str, data: impl AsRef<[u8]>) {
        let path = self.root.join(path);
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(path, data).unwrap();
    }
    fn commit(&self, message: &str) {
        self.cmd(&["add", "-A"]);
        self.cmd(&["commit", "-qm", message]);
    }
    fn git(&self) -> Git<'_> {
        Git::new(self, self.root.to_str().unwrap())
            .without_filters()
            .unwrap()
    }
    fn tree(&self) -> Worktree {
        self.git().worktrees().unwrap().remove(0)
    }
    fn snapshot(&self, mode: Mode) -> Snapshot {
        let git = self.git();
        Snapshot::capture(
            &git,
            self.tree(),
            git.resolve("auto").unwrap(),
            mode,
            MEMORY_LIMIT,
        )
        .unwrap()
    }
}

impl Runner for Repo {
    fn run(&self, command: &host::Command) -> Result<ProcessOutput> {
        assert_eq!(command.program, "git");
        for flag in [
            "--no-optional-locks",
            "--no-lazy-fetch",
            "--no-replace-objects",
            "core.hooksPath=/dev/null",
            "core.fsmonitor=false",
            "maintenance.auto=false",
            "gc.auto=0",
        ] {
            assert!(command.args.iter().any(|a| a == flag));
        }
        let output = git_at(&self.root, &[])
            .args(&command.args)
            .output()
            .unwrap();
        if self.mutate.get() && command.args.iter().any(|arg| arg == "--no-index") {
            let now = fs::read_to_string(self.root.join("unstable")).unwrap();
            self.write("unstable", if now == "a" { "b" } else { "a" });
        }
        Ok(ProcessOutput {
            status: output.status.code(),
            stdout: String::from_utf8_lossy(&output.stdout).into(),
            stderr: String::from_utf8_lossy(&output.stderr).into(),
        })
    }
}

fn file<'a>(s: &'a Snapshot, path: &str) -> &'a Change {
    s.changes
        .iter()
        .find(|f| f.path == path)
        .unwrap_or_else(|| panic!("missing {path}: {s:?}"))
}

#[test]
fn committed_is_pinned_to_merge_base_and_head() {
    let repo = Repo::new();
    repo.write("src/a.txt", "branch\n");
    repo.commit("edit");
    repo.cmd(&["switch", "-q", "main"]);
    repo.write("only-main", "other\n");
    repo.commit("advance base");
    repo.cmd(&["switch", "-q", "feature"]);
    let snapshot = repo.snapshot(Mode::Committed);
    assert_ne!(snapshot.base.oid, snapshot.start);
    assert_eq!(snapshot.changes.len(), 1);
    assert_eq!(snapshot.mode, Mode::Committed);
    assert_eq!(snapshot.tree.label(), "feature");
    repo.write("src/a.txt", "later\n");
    repo.commit("later");
    let c = file(&snapshot, "src/a.txt");
    assert_eq!(
        c.preview(&repo.git()).unwrap(),
        (Some("original\n".into()), Some("branch\n".into()))
    );
    assert_ne!(
        c.identity(),
        file(&repo.snapshot(Mode::Committed), "src/a.txt").identity()
    );
    assert!(c.can_mark() && c.has_source());
}

#[test]
fn disk_uses_saved_bytes_not_index_and_keeps_previous_snapshot() {
    let repo = Repo::new();
    repo.write("src/a.txt", "staged\n");
    repo.cmd(&["add", "src/a.txt"]);
    repo.write("src/a.txt", "disk\r\nλ");
    repo.write("new folder/新 文件.txt", "a\n+++\n\\\n");
    repo.write("-n", "");
    repo.write("hidden.ignored", "excluded\n");
    repo.cmd(&["rm", "-q", "src/delete.txt"]);
    let index = fs::read(repo.root.join(".git/index")).unwrap();
    let s = repo.snapshot(Mode::Disk);
    assert_eq!(fs::read(repo.root.join(".git/index")).unwrap(), index);
    assert_eq!(s.changes.len(), 4);
    assert!(s.bytes > 0);
    assert_eq!(file(&s, "src/delete.txt").status, "deleted");
    assert!(!file(&s, "src/delete.txt").has_source());
    assert_eq!(
        file(&s, "-n").preview(&repo.git()).unwrap(),
        (None, Some(String::new()))
    );
    let new = file(&s, "new folder/新 文件.txt");
    assert_eq!(new.status, "untracked");
    assert_eq!(
        new.preview(&repo.git()).unwrap().1.as_deref(),
        Some("a\n+++\n\\\n")
    );
    repo.write("src/a.txt", "later");
    let change = file(&s, "src/a.txt");
    assert_eq!(
        change.preview(&repo.git()).unwrap().1.as_deref(),
        Some("disk\r\nλ")
    );
    let refreshed = repo.snapshot(Mode::Disk);
    assert_ne!(change.identity(), file(&refreshed, "src/a.txt").identity());
    assert_eq!(new.identity(), file(&refreshed, &new.path).identity());
    assert!(repo.snapshot(Mode::Committed).changes.is_empty());
}

#[test]
fn rename_and_recreated_deletion_are_not_duplicate_files() {
    let repo = Repo::new();
    repo.cmd(&["mv", "src/a.txt", "moved.txt"]);
    repo.cmd(&["rm", "-q", "src/delete.txt"]);
    repo.write("src/delete.txt", "recreated");
    let s = repo.snapshot(Mode::Disk);
    assert_eq!(s.changes.len(), 2);
    let renamed = file(&s, "moved.txt");
    assert_eq!(renamed.previous.as_deref(), Some("src/a.txt"));
    assert_eq!(renamed.status, "renamed");
    let file = file(&s, "src/delete.txt");
    assert_eq!(
        file.preview(&repo.git()).unwrap(),
        (Some("deleted\n".into()), Some("recreated".into()))
    );
    repo.write("src/delete.txt", "deleted\n");
    assert_eq!(repo.snapshot(Mode::Disk).changes.len(), 1);
}

#[test]
fn linked_tree_handles_committed_and_dirty_sides_and_detached_head() {
    let repo = Repo::new();
    let sibling = repo.root.with_file_name("other worktree");
    repo.cmd(&[
        "worktree",
        "add",
        "-q",
        "-b",
        "agent/task",
        sibling.to_str().unwrap(),
        "main",
    ]);
    fs::write(sibling.join("src/a.txt"), "in sibling\n").unwrap();
    checked(
        git_at(&sibling, &["commit", "-qam", "sibling"])
            .output()
            .unwrap(),
    );
    fs::write(sibling.join("untracked"), "new in sibling\n").unwrap();
    let source = repo.git();
    let other = source.worktrees().unwrap().remove(1);
    assert_eq!(other.label(), "agent/task");
    let git = Git::new(&repo, &other.path).without_filters().unwrap();
    assert!(same_root(&git.root().unwrap(), &other.path));
    let base = source.resolve("main").unwrap();
    let committed = Snapshot::capture(
        &git,
        other.clone(),
        base.clone(),
        Mode::Committed,
        MEMORY_LIMIT,
    )
    .unwrap();
    assert_eq!(committed.changes.len(), 1);
    let disk = Snapshot::capture(&git, other, base, Mode::Disk, MEMORY_LIMIT).unwrap();
    assert_eq!(
        file(&disk, "untracked").preview(&git).unwrap().1.unwrap(),
        "new in sibling\n"
    );
    assert!(repo.snapshot(Mode::Disk).changes.is_empty());
    checked(
        git_at(&sibling, &["switch", "-q", "--detach"])
            .output()
            .unwrap(),
    );
    assert_eq!(source.worktrees().unwrap()[1].label().len(), 10);
}

#[test]
fn base_accepts_only_exact_branch_names_and_never_fetches() {
    let repo = Repo::new();
    let git = repo.git();
    for name in [
        "--help",
        "--output=v",
        "HEAD~1",
        "main^",
        "main@{1}",
        "refs/tags/main",
        "main..HEAD",
        "main:src",
        "unknown",
    ] {
        assert!(git.resolve(name).is_err(), "accepted {name}");
    }
    assert_eq!(git.resolve("").unwrap().name, "refs/heads/main");
    repo.cmd(&["update-ref", "refs/remotes/origin/main", "main"]);
    repo.cmd(&[
        "symbolic-ref",
        "refs/remotes/origin/HEAD",
        "refs/remotes/origin/main",
    ]);
    let base = git.resolve("auto").unwrap();
    assert_eq!(base.name, "refs/remotes/origin/main");
    assert_eq!(base, git.resolve("origin/main").unwrap());
    assert_eq!(base, git.resolve("refs/remotes/origin/main").unwrap());
}

#[test]
fn a_same_size_race_cannot_be_presented_as_a_stable_snapshot() {
    let repo = Repo::new();
    repo.write("unstable", "a");
    repo.mutate.set(true);
    let git = repo.git();
    let result = Snapshot::capture(
        &git,
        repo.tree(),
        git.resolve("").unwrap(),
        Mode::Disk,
        MEMORY_LIMIT,
    );
    assert!(matches!(result, Err(Error::Failed(s)) if s.contains("changed during capture")));
}

#[test]
fn budget_exhaustion_and_binary_previews_are_explicit() {
    let repo = Repo::new();
    repo.write("binary", [0, 1, 2, 3]);
    repo.write("invalid-text", [0xff, 0xf0]);
    repo.write("large", vec![b'x'; crate::git::SIDE_LIMIT + 100]);
    let disk = repo.snapshot(Mode::Disk);
    for path in ["binary", "invalid-text", "large"] {
        assert!(file(&disk, path).preview(&repo.git()).is_err());
    }
    repo.commit("binary");
    let committed = repo.snapshot(Mode::Committed);
    for path in ["binary", "invalid-text", "large"] {
        assert!(file(&committed, path).preview(&repo.git()).is_err());
    }
    repo.write("src/a.txt", "too much\n");
    let git = repo.git();
    assert!(Snapshot::capture(&git, repo.tree(), git.resolve("").unwrap(), Mode::Disk, 3).is_err());
}

#[cfg(unix)]
#[test]
fn links_are_summaries_and_git_helpers_are_never_called() {
    let repo = Repo::new();
    repo.write(".gitattributes", "*.txt filter=test diff=test\n");
    for option in [
        "filter.test.clean",
        "filter.test.process",
        "diff.test.textconv",
        "diff.test.command",
        "diff.external",
        "core.fsmonitor",
    ] {
        repo.cmd(&["config", option, "touch helper-was-called"]);
    }
    repo.cmd(&["config", "filter.test.required", "true"]);
    repo.write("src/a.txt", "dirty text\n");
    std::os::unix::fs::symlink("src/a.txt", repo.root.join("link.txt")).unwrap();
    let s = repo.snapshot(Mode::Disk);
    assert_eq!(
        file(&s, "src/a.txt")
            .preview(&repo.git())
            .unwrap()
            .1
            .unwrap(),
        "dirty text\n"
    );
    assert!(!file(&s, "link.txt").has_source());
    assert!(file(&s, "link.txt").preview(&repo.git()).is_err());
    assert!(!repo.root.join("helper-was-called").exists());
}

#[cfg(unix)]
#[test]
fn directory_links_do_not_substitute_files_named_null() {
    let repo = Repo::new();
    let outside = repo.root.with_file_name("outside");
    fs::create_dir(&outside).unwrap();
    fs::write(outside.join("null"), "must not be previewed").unwrap();
    std::os::unix::fs::symlink(&outside, repo.root.join("link")).unwrap();
    for _ in 0..2 {
        let snapshot = repo.snapshot(Mode::Disk);
        let change = file(&snapshot, "link");
        assert!(!change.can_mark());
        assert!(!change.has_source());
        assert!(change.preview(&repo.git()).is_err());
        let _ = fs::remove_file(outside.join("null"));
    }
}

#[test]
fn progress_advances_within_the_filter_and_follows_only_unchanged_pairs() {
    use crate::review::{History, Review, scope};
    let repo = Repo::new();
    for f in ["a", "b", "c"] {
        repo.write(&format!("src/pkg/{f}.rs"), f);
    }
    let snapshot = repo.snapshot(Mode::Disk);
    let storage_key = scope(&snapshot.tree, &snapshot.base, Mode::Disk);
    assert_ne!(
        storage_key,
        scope(&snapshot.tree, &snapshot.base, Mode::Committed)
    );
    let mut review = Review::new(snapshot, History::default());
    review.search("SRC.pkg.");
    assert_eq!(review.visible.len(), 3);
    review.filter();
    let a = review.comparison(0).to_owned();
    review.toggle(&a).unwrap();
    assert_eq!(review.current().unwrap().path, "src/pkg/b.rs");
    assert!(review.toggle(&a).is_err(), "ignore late marks");
    review.step(1);
    let c = review.comparison(2).to_owned();
    review.toggle(&c).unwrap();
    assert_eq!(review.current().unwrap().path, "src/pkg/b.rs");
    let b = review.comparison(1).to_owned();
    review.toggle(&b).unwrap();
    assert!(review.visible.is_empty());
    assert!(review.current().is_none());
    assert_eq!(review.reviewed(), 3);
    repo.write("src/pkg/a.rs", "a new revision");
    review.replace(repo.snapshot(Mode::Disk));
    assert_eq!(review.reviewed(), 2);
    assert_eq!(review.current().unwrap().path, "src/pkg/a.rs");
    assert!(review.locate(&a).is_err());
    assert!(review.locate(&c).is_err(), "hidden file cannot be selected");
    review.filter();
    review.locate(&c).unwrap();
    let host = openidea_plugin::mock::MockHost::install();
    review.history.save(&storage_key).unwrap();
    let data = format!("{:?}", host.storage());
    assert!(!data.contains("src/pkg") && !data.contains("a new revision"));
    let restored = Review::new(
        repo.snapshot(Mode::Disk),
        History::load(&storage_key).unwrap(),
    );
    assert_eq!(restored.current().unwrap().path, "src/pkg/c.rs");
    assert_eq!(restored.reviewed(), 2);
    assert!(restored.history.pinned().is_none());
    History::clear().unwrap();
    assert!(host.storage().is_empty());
}

#[test]
fn search_finds_the_old_name_and_committed_history_uses_a_pinned_pair() {
    use crate::review::{History, Review};
    let repo = Repo::new();
    repo.cmd(&["mv", "src/a.txt", "moved"]);
    repo.commit("move");
    let mut r = Review::new(repo.snapshot(Mode::Committed), History::default());
    assert_eq!(
        r.history.pinned(),
        Some((r.snapshot.base.oid.as_str(), r.snapshot.tree.head.as_str()))
    );
    r.search("nonexistent");
    assert!(r.current().is_none());
    r.search("SRC/A");
    assert_eq!(r.current().unwrap().path, "moved");
    assert_eq!(r.by_row(r.row_key(0)), Some(0));
    let moved = r.comparison(0).to_owned();
    r.toggle(&moved).unwrap();
    assert_eq!(r.reviewed(), 1);
    r.reset();
    assert_eq!(r.reviewed(), 0);
}

#[test]
fn unrelated_histories_warn_instead_of_showing_an_empty_review() {
    let repo = Repo::new();
    repo.cmd(&["switch", "-q", "--orphan", "island"]);
    repo.write("new", "first commit");
    repo.commit("unrelated");
    let git = repo.git();
    let result = git.merge_base(&git.resolve("main").unwrap().oid, &git.head().unwrap());
    assert!(matches!(result, Err(Error::Failed(msg)) if msg.contains("No common commit")));
}

#[test]
fn index_only_changes_and_conflicts_are_read_from_the_right_side() {
    let repo = Repo::new();
    repo.write("src/a.txt", "staged only\n");
    repo.cmd(&["add", "src/a.txt"]);
    let disk = repo.snapshot(Mode::Disk);
    assert_eq!(
        file(&disk, "src/a.txt")
            .preview(&repo.git())
            .unwrap()
            .1
            .as_deref(),
        Some("staged only\n")
    );
    repo.commit("ours");
    repo.cmd(&["switch", "-q", "main"]);
    repo.write("src/a.txt", "main changed\n");
    repo.commit("theirs");
    repo.cmd(&["switch", "-q", "feature"]);
    let merge = git_at(&repo.root, &["merge", "--no-edit", "main"])
        .output()
        .unwrap();
    assert_eq!(merge.status.code(), Some(1));
    let index = fs::read(repo.root.join(".git/index")).unwrap();
    let disk = repo.snapshot(Mode::Disk);
    let conflict = file(&disk, "src/a.txt");
    assert_eq!(conflict.status, "conflicted");
    assert_eq!(
        conflict.preview(&repo.git()).unwrap().1.unwrap(),
        fs::read_to_string(repo.root.join("src/a.txt")).unwrap()
    );
    assert_eq!(fs::read(repo.root.join(".git/index")).unwrap(), index);
}
