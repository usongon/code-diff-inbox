use crate::git::{Git, Local, Worktree, same_root};
use crate::review::{History, Review, scope};
use crate::snapshot::{MEMORY_LIMIT, Mode, Snapshot};
use crate::{Error, Result, fingerprint};
use openidea_plugin::views::{View, ViewEvent, Viewport, Views, WebTab};
use openidea_plugin::{
    Invocation, NotificationLevel, PickItem, Plugin, ProgramState, Project, host,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::{cell::RefCell, collections::BTreeMap};

const TAB: &str = "inbox";
const NAME: &str = "Code Diff Inbox";

#[derive(Default)]
pub struct Inbox;

pub fn tr<'a>(en: &'a str, zh: &'a str) -> &'a str {
    if host::locale().starts_with("zh") {
        zh
    } else {
        en
    }
}

pub fn display(text: &str, max: usize) -> String {
    let mut out = String::new();
    for c in text.chars() {
        let c = if c.is_control() { ' ' } else { c };
        if out.len() + c.len_utf8() > max - 3 {
            out.push('…');
            break;
        }
        out.push(c);
    }
    out
}

// The SDK's command and native review exports share one serial Wasm instance.
// Revisions invalidate late messages; only host-supplied roots can open a tab.
thread_local! {
    static TABS: RefCell<BTreeMap<String, Session>> = const { RefCell::new(BTreeMap::new()) };
}

pub struct Session {
    pub key: String,
    pub project: String,
    pub repo: String,
    scope: String,
    resumed: bool,
    pub review: Review,
}

pub fn with_session<T>(
    key: &str,
    root: &str,
    revision: Option<u32>,
    f: impl FnOnce(&mut Session) -> Result<T>,
) -> Result<T> {
    TABS.with_borrow_mut(|tabs| {
        let session = tabs
            .get_mut(key)
            .filter(|s| s.project == root)
            .ok_or(Error::Stale)?;
        if revision.is_some_and(|r| r != session.review.revision) {
            return Err(Error::Stale);
        }
        f(session)
    })
}

impl Session {
    pub fn save(&self) -> Result<()> {
        self.review.history.save(&self.scope)
    }

    fn tab(&self) -> WebTab {
        let s = &self.review.snapshot;
        let mode = if s.mode == Mode::Disk {
            tr("Disk", "磁盘")
        } else {
            tr("Commits", "已提交")
        };
        let title = format!("{} · {mode}", display(s.tree.label(), 200));
        WebTab::new(TAB, self.key.clone(), title)
    }

    fn can_open(&self) -> bool {
        let s = &self.review.snapshot;
        same_root(&self.repo, &s.tree.path) && self.review.current().is_some_and(|c| c.has_source())
    }

    pub fn send(&self, reveal: bool, error: Option<&str>) -> Result<()> {
        self.reply(reveal, error, None)
    }

    fn reply(&self, reveal: bool, error: Option<&str>, action: Option<Action>) -> Result<()> {
        let r = &self.review;
        let snap = &r.snapshot;
        let base = snap
            .base
            .name
            .strip_prefix("refs/heads/")
            .or_else(|| snap.base.name.strip_prefix("refs/remotes/"))
            .unwrap_or(&snap.base.name);
        // The web page receives labels and progress, never either side of the diff.
        let data = json!({
            "lang": host::locale(), "mode": snap.mode, "branch": snap.tree.label(),
            "root": snap.tree.path, "head": &snap.tree.head[..10], "base": base, "start": &snap.start[..10],
            "resumed": self.resumed, "revision": r.revision, "reveal": reveal,
            "selected": r.selected.map(|i| r.comparison(i)), "file": r.current().map(|c| &c.path),
            "markable": r.current().is_some_and(|c| c.can_mark()), "source": self.can_open(),
            "marked": r.selected.is_some_and(|i| r.marked(i)),
            "reviewed": r.reviewed(), "pending": r.pending_only, "total": snap.changes.len(),
            "position": r.position().map(|pos| pos + 1), "count": r.visible.len(),
            "query": r.query, "error": error, "reply": action,
        });
        host::post_tab_message(TAB, &self.key, &data.to_string())
    }
}

fn choose_repository(project: &Project) -> Result<String> {
    let roots = project.vcs_roots()?;
    match roots.as_slice() {
        [] => Err(tr(
            "Open a trusted Git project first.",
            "请先打开受信任的 Git 项目。",
        )
        .into()),
        [only] => Ok(only.clone()),
        _ => {
            let items = roots
                .iter()
                .enumerate()
                .map(|(i, p)| PickItem::new(&i.to_string(), &display(p, 500)))
                .collect::<Vec<_>>();
            let selected =
                host::pick(tr("Repository", "选择仓库"), &items)?.ok_or(Error::Cancelled)?;
            let index = selected.parse::<usize>().map_err(|_| Error::Stale)?;
            roots.get(index).cloned().ok_or(Error::Stale)
        }
    }
}

fn pick_tree(trees: &[Worktree]) -> Result<Worktree> {
    let items = trees
        .iter()
        .enumerate()
        .map(|(i, t)| {
            PickItem::new(&i.to_string(), &display(t.label(), 200))
                .description(&display(&format!("{}  {}", &t.head[..10], t.path), 900))
        })
        .collect::<Vec<_>>();
    let key = host::pick(tr("Review a worktree", "选择要审查的工作树"), &items)?
        .ok_or(Error::Cancelled)?;
    let index = key.parse::<usize>().map_err(|_| Error::Stale)?;
    trees.get(index).cloned().ok_or(Error::Stale)
}

enum Target<'a> {
    Here,
    Choose,
    Known(&'a str),
}

/// Refresh replaces a snapshot only after Git and the second disk pass both
/// succeed. Switching modes or worktrees focuses an independent keyed tab.
fn open(
    project: &Project,
    repo: &str,
    target: Target<'_>,
    mode: Mode,
    refresh: bool,
) -> Result<()> {
    let root = project.root()?;
    let task = host::begin_task(tr("Preparing code review", "正在准备代码审查"), true);
    let runner = Local {
        project,
        task: Some(&task),
    };
    let source = Git::new(&runner, repo);
    let trees = source.worktrees()?;
    if trees.is_empty() {
        return Err(tr("This repository has no commits yet.", "此仓库还没有提交。").into());
    }
    let tree = match target {
        Target::Choose => pick_tree(&trees)?,
        other => {
            let current = source.root()?;
            let wanted = if let Target::Known(p) = other {
                p
            } else {
                &current
            };
            trees
                .into_iter()
                .find(|tree| same_root(&tree.path, wanted))
                .ok_or_else(|| {
                    Error::from(tr("Worktree no longer available.", "工作树已不可用。"))
                })?
        }
    };
    let git = Git::new(&runner, &tree.path);
    if !same_root(&git.root()?, &tree.path) || git.head()? != tree.head {
        return Err(tr("Worktree has moved. Try again.", "工作树已变化，请重试。").into());
    }
    let setting = host::setting_string("base").unwrap_or_default();
    let base = git.resolve(&setting)?;
    let scope = scope(&tree, &base, mode);
    let key = fingerprint(&[&root, &scope]);
    if !refresh && let Some(tab) = TABS.with_borrow(|tabs| tabs.get(&key).map(Session::tab)) {
        return host::open_web_tab(&tab);
    }
    let budget = TABS.with_borrow(|tabs| {
        let used: usize = tabs
            .values()
            .filter(|s| s.key != key)
            .map(|s| s.review.snapshot.bytes)
            .sum();
        MEMORY_LIMIT.saturating_sub(used)
    });
    let history = History::load(&scope)?;
    let git = git.without_filters()?;
    let pinned = history
        .pinned()
        .filter(|_| {
            mode == Mode::Committed && !refresh && host::setting_bool("resume").unwrap_or(true)
        })
        .filter(|(b, h)| *b != base.oid || *h != tree.head);
    let mut resumed = false;
    let mut saved = None;
    if let Some((b, h)) = pinned {
        let mut old_tree = tree.clone();
        old_tree.head = h.into();
        let mut old_base = base.clone();
        old_base.oid = b.into();
        match Snapshot::capture(&git, old_tree, old_base, mode, budget) {
            Ok(snapshot) => {
                saved = Some(snapshot);
                resumed = true;
            }
            Err(Error::Cancelled) => return Err(Error::Cancelled),
            Err(_) => host::notify(
                NotificationLevel::Warning,
                NAME,
                tr(
                    "Saved commits are unavailable. Comparing the current local revisions.",
                    "上次的提交已不可用，正在比较当前本地版本。",
                ),
            ),
        }
    }
    let snapshot = match saved {
        Some(snapshot) => snapshot,
        None => Snapshot::capture(&git, tree, base, mode, budget)?,
    };
    if task.is_cancelled() {
        return Err(Error::Cancelled);
    }
    let tab = TABS.with_borrow_mut(|tabs| -> Result<WebTab> {
        if let Some(session) = tabs.get_mut(&key) {
            session.review.replace(snapshot);
            session.resumed = false;
            session.save()?;
            return Ok(session.tab());
        }
        let session = Session {
            key: key.clone(),
            project: root,
            repo: repo.to_owned(),
            scope,
            resumed,
            review: Review::new(snapshot, history),
        };
        session.save()?;
        let tab = session.tab();
        tabs.insert(key.clone(), session);
        Ok(tab)
    })?;
    if let Err(e) = host::open_web_tab(&tab) {
        if !refresh {
            TABS.with_borrow_mut(|tabs| tabs.remove(&key));
        }
        return Err(e);
    }
    Ok(())
}

fn clear_history() -> Result<()> {
    let choices = [
        PickItem::new("no", tr("Cancel", "取消")),
        PickItem::new(
            "yes",
            tr(
                "Clear marks and saved positions in all projects",
                "清除全部项目的已审标记和上次位置",
            ),
        ),
    ];
    if host::pick(tr("Clear review history?", "清除审查记录？"), &choices)?.as_deref()
        == Some("yes")
    {
        History::clear()?;
        TABS.with_borrow_mut(|tabs| {
            for session in tabs.values_mut() {
                session.review.reset();
                let _ = session.send(true, None);
            }
        });
        host::notify(
            NotificationLevel::Info,
            NAME,
            tr("Review history cleared.", "审查记录已清除。"),
        );
    }
    Ok(())
}

impl Plugin for Inbox {
    fn run_command(
        &mut self,
        id: &str,
        ctx: &Invocation,
        _: Option<&str>,
    ) -> Result<Option<String>> {
        if id == "clear" {
            clear_history()?;
            return Ok(None);
        }
        let project = ctx.project().ok_or_else(|| {
            Error::from(tr(
                "Open a trusted Git project first.",
                "请先打开受信任的 Git 项目。",
            ))
        })?;
        match host::program_state("git", Some(&project))? {
            ProgramState::Ready => {}
            ProgramState::NotApproved => {
                if host::approve_program("git")? != ProgramState::Ready {
                    return Err(Error::Cancelled);
                }
            }
            _ => {
                return Err(tr(
                    "Approve the Git executable in Settings → Plugins → Code Diff Inbox.",
                    "请在 设置 → 插件 → Code Diff Inbox 中确认 Git 可执行文件。",
                )
                .into());
            }
        }
        let (target, mode) = match id {
            "open" | "committed" => (Target::Here, Mode::Committed),
            "disk" => (Target::Here, Mode::Disk),
            "worktree" => (Target::Choose, Mode::Committed),
            _ => return Err(Error::NotFound(id.into())),
        };
        let result =
            choose_repository(&project).and_then(|repo| open(&project, &repo, target, mode, false));
        match result {
            Ok(()) | Err(Error::Cancelled) => Ok(None),
            Err(err) => Err(err),
        }
    }
}

#[derive(Clone, Copy, Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
enum Action {
    Ready,
    Search,
    Filter,
    Mark,
    Prev,
    Next,
    Source,
    Refresh,
    Worktree,
    Committed,
    Disk,
    Settings,
}

#[derive(Deserialize)]
struct Message {
    action: Action,
    revision: Option<u32>,
    selected: Option<String>,
    query: Option<String>,
}

fn handle_tab(project: &Project, key: &str, msg: Message) -> Result<bool> {
    let root = project.root()?;
    if matches!(msg.action, Action::Ready) {
        return Ok(true);
    }
    let revision = msg.revision.ok_or(Error::Stale)?;
    let target = with_session(key, &root, Some(revision), |session| {
        let r = &mut session.review;
        if matches!(
            msg.action,
            Action::Mark | Action::Source | Action::Next | Action::Prev
        ) && msg.selected.as_deref() != r.selected.map(|i| r.comparison(i))
        {
            return Err(Error::Stale);
        }
        match msg.action {
            Action::Search => r.search(msg.query.as_deref().unwrap_or("")),
            Action::Filter => r.filter(),
            Action::Mark => r.toggle(msg.selected.as_deref().ok_or(Error::Stale)?)?,
            Action::Prev => r.step(-1),
            Action::Next => r.step(1),
            Action::Source => {
                if !session.can_open() {
                    return Err(Error::Stale);
                }
                let r = &session.review;
                let file = r.current().ok_or(Error::Stale)?;
                let path = format!("{}/{}", r.snapshot.tree.path, file.path);
                host::open_editor(&path, None)?;
                return Ok(None);
            }
            Action::Settings => {
                host::open_settings(Some("#base"))?;
                return Ok(None);
            }
            _ => {
                return Ok(Some((
                    session.repo.clone(),
                    r.snapshot.tree.path.clone(),
                    r.snapshot.mode,
                )));
            }
        }
        session.save()?;
        Ok(None)
    })?;
    if let Some((repo, path, mode)) = target {
        let (target, mode, refresh) = match msg.action {
            Action::Refresh => (Target::Known(&path), mode, true),
            Action::Worktree => (Target::Choose, mode, false),
            Action::Committed => (Target::Known(&path), Mode::Committed, false),
            Action::Disk => (Target::Known(&path), Mode::Disk, false),
            _ => return Err(Error::Stale),
        };
        open(project, &repo, target, mode, refresh)?;
        return Ok(refresh);
    }
    Ok(!matches!(msg.action, Action::Source | Action::Settings))
}

impl Views for Inbox {
    fn render(&mut self, _: &str, _: Option<Viewport>, _: &Invocation) -> Result<View> {
        Ok(View::message(NAME))
    }

    fn handle(&mut self, view: &str, event: ViewEvent, ctx: &Invocation) -> Result<()> {
        if view != TAB {
            return Ok(());
        }
        if let Some(key) = event.tab_closed() {
            TABS.with_borrow_mut(|tabs| tabs.remove(&key));
        } else if let Some(message) = event.tab_message() {
            let project = ctx.project().ok_or(Error::Stale)?;
            let root = project.root()?;
            let msg: Message = serde_json::from_str(&message.text)
                .map_err(|_| Error::Invalid("unknown review message".into()))?;
            let action = msg.action;
            let (reveal, err) = match handle_tab(&project, &message.key, msg) {
                Ok(reveal) => (reveal, None),
                Err(Error::Cancelled) => (false, None),
                Err(err) => (false, Some(err.to_string())),
            };
            if let Err(e) = with_session(&message.key, &root, None, |s| {
                s.reply(reveal, err.as_deref(), Some(action))
            }) {
                let error = tr(
                    "Review expired. Reopen Code Diff Inbox from Tools.",
                    "审查已过期，请从工具菜单重新打开 Code Diff Inbox。",
                );
                host::post_tab_message(
                    TAB,
                    &message.key,
                    &json!({"error": error, "expired": true}).to_string(),
                )
                .map_err(|_| e)?;
            }
        }
        Ok(())
    }
}
