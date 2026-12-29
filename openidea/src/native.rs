//! OpenIDEA owns the file tree, editor, syntax colours, keyboard and splitter.
//! One resource per mounted comparison. Old revisions cannot read a new pair.
use crate::app::{Inbox, Session, display, tr, with_session};
use crate::git::{Git, Local};
use crate::review::folder_key;
use crate::snapshot::Mode;
use openidea_plugin::Project;
use openidea_plugin::change_review::*;
use std::collections::BTreeSet;

pub struct Pane {
    key: String,
    root: String,
    revision: u32,
}

fn guest(e: crate::Error) -> Error {
    match e {
        crate::Error::Cancelled => Error::Cancelled,
        crate::Error::Stale => Error::Stale,
        _ => Error::Failed(e.to_string()),
    }
}

fn project(ctx: &Invocation) -> Result<Project, Error> {
    openidea_plugin::Invocation::__new(ctx)
        .project()
        .ok_or(Error::Stale)
}

impl Guest for Inbox {
    type ReviewView = Pane;

    fn open(view: String, ctx: &Invocation) -> Result<Option<ReviewView>, Error> {
        let Some((revision, key)) = view
            .strip_prefix("tab:inbox:")
            .and_then(|s| s.split_once(':'))
        else {
            return Ok(None);
        };
        let root = project(ctx)?.root().map_err(guest)?;
        let revision = revision.parse().map_err(|_| Error::Stale)?;
        with_session(key, &root, Some(revision), |_| Ok(())).map_err(guest)?;
        Ok(Some(ReviewView::new(Pane {
            key: key.into(),
            root,
            revision,
        })))
    }
}

impl Pane {
    fn access<T>(&self, f: impl FnOnce(&mut Session) -> crate::Result<T>) -> Result<T, Error> {
        with_session(&self.key, &self.root, Some(self.revision), f).map_err(guest)
    }

    fn preview(&self, target: &Target, ctx: &Invocation) -> Result<FileDiff, Error> {
        let project = project(ctx)?;
        self.access(|session| {
            let r = &session.review;
            let i = r
                .by_row(&target.row_key)
                .filter(|&i| r.comparison(i) == target.comparison_key)
                .ok_or(crate::Error::Stale)?;
            let change = &r.snapshot.changes[i];
            // Read only immutable object IDs. A linked worktree may already
            // have moved or disappeared; its objects live in the shared repo.
            let runner = Local {
                project: &project,
                task: None,
            };
            let git = Git::new(&runner, &session.repo);
            let (left, right) = change.preview(&git)?;
            let right_label = match r.snapshot.mode {
                Mode::Committed => &r.snapshot.tree.head[..10],
                Mode::Disk => tr("Disk snapshot", "磁盘快照"),
            };
            Ok(FileDiff {
                left,
                right,
                left_label: Some(r.snapshot.start[..10].into()),
                right_label: Some(right_label.into()),
                title: Some(display(&change.path, 240)),
            })
        })
    }
}

fn model(session: &Session) -> Review {
    let r = &session.review;
    let mut rows = Vec::new();
    let mut folders = BTreeSet::new();
    // Fall back to a flat listing if grouping would exceed the host row
    // or nesting limit. Never truncate the list of files.
    let flat = r.history.flat
        || r.visible.iter().any(|&i| {
            let path = &r.snapshot.changes[i].path;
            for (depth, (end, _)) in path.match_indices('/').enumerate() {
                folders.insert(&path[..end]);
                if depth >= 128 || folders.len() + r.visible.len() > 20_000 {
                    return true;
                }
            }
            false
        });
    folders.clear();
    for &i in &r.visible {
        let change = &r.snapshot.changes[i];
        let path = change.path.as_str();
        let mut parent = None;
        if !flat {
            for (end, _) in path.match_indices('/') {
                let prefix = &path[..end];
                let key = folder_key(prefix);
                if folders.insert(prefix) {
                    rows.push(Row::Group(TreeItem {
                        label: display(prefix.rsplit('/').next().unwrap_or(prefix), 512),
                        expanded: !r.collapsed.contains(&key),
                        key: key.clone(),
                        parent,
                        icon: Some("folder".into()),
                        detail: None,
                        expandable: true,
                    }));
                }
                parent = Some(key);
            }
        }
        let mut detail = Vec::new();
        if r.marked(i) {
            detail.push("✓".to_string());
        }
        if let Some(old) = &change.previous {
            detail.push(format!("← {}", display(old, 900)));
        } else if flat && let Some((dir, _)) = path.rsplit_once('/') {
            detail.push(display(dir, 900));
        }
        rows.push(Row::File(File {
            item: TreeItem {
                key: r.row_key(i).to_owned(),
                parent,
                label: display(path.rsplit('/').next().unwrap_or(path), 512),
                icon: None,
                detail: (!detail.is_empty()).then(|| detail.join("  ")),
                expandable: false,
                expanded: false,
            },
            file_name: display(path, 1024),
            status: change.status.into(),
            comparison_key: r.comparison(i).to_owned(),
        }));
    }
    Review {
        rows,
        grouping: if flat { "flat" } else { "directory" }.into(),
        toolbar: vec![],
        status: None,
    }
}

impl GuestReviewView for Pane {
    fn render(&self, _: &Invocation) -> Result<Review, Error> {
        self.access(|session| Ok(model(session)))
    }

    fn handle(&self, event: Event, ctx: &Invocation) -> Result<(), Error> {
        if let Event::Tree(ViewEvent::Activate(row_key)) = event {
            let comparison_key = self.access(|session| {
                let r = &session.review;
                let i = r.by_row(&row_key).ok_or(crate::Error::Stale)?;
                Ok(r.comparison(i).to_owned())
            })?;
            let target = Target {
                row_key,
                comparison_key,
            };
            let diff = self.preview(&target, ctx)?;
            return open_diff(&target, &diff, diff.title.as_deref());
        }
        self.access(|session| {
            let r = &mut session.review;
            match event {
                Event::Tree(ViewEvent::Select(key)) => {
                    r.select(r.by_row(&key));
                    session.save()?;
                    session.send(false, None)?;
                }
                Event::Tree(ViewEvent::Expand(key)) => {
                    r.collapsed.remove(&key);
                }
                Event::Tree(ViewEvent::Collapse(key)) => {
                    r.collapsed.insert(key);
                }
                Event::SetGrouping(group) => {
                    r.history.flat = group == "flat";
                    session.save()?;
                }
                Event::ExpandAll => r.collapsed.clear(),
                Event::CollapseAll => {
                    for &i in &r.visible {
                        let path = &r.snapshot.changes[i].path;
                        for (end, _) in path.match_indices('/') {
                            r.collapsed.insert(folder_key(&path[..end]));
                        }
                    }
                }
                Event::Locate(key) => {
                    r.locate(&key)?;
                    session.save()?;
                    session.send(false, None)?;
                }
                Event::Other(_) => {}
                _ => return Err(crate::Error::Invalid("unsupported review action".into())),
            }
            Ok(())
        })
    }

    fn read_preview(&self, target: Target, ctx: &Invocation) -> Result<Preview, Error> {
        let body = match self.preview(&target, ctx) {
            Ok(diff) => PreviewBody::Diff(diff),
            Err(Error::Failed(reason)) => PreviewBody::Message(reason),
            Err(e) => return Err(e),
        };
        Ok(Preview { body, target })
    }
}

openidea_plugin::change_review::export!(Inbox with_types_in openidea_plugin::change_review);
