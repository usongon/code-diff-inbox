//! Per-tab selection, filters and persisted progress. History contains no
//! working files, file names, folder names, or search strings.
use crate::git::{Base, Worktree, nonzero};
use crate::snapshot::{Change, Mode, Snapshot};
use crate::{Error, Result, fingerprint};
use openidea_plugin::host;
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;

const HISTORY: &str = "review-v1-";

pub fn scope(tree: &Worktree, base: &Base, mode: Mode) -> String {
    let branch = if tree.branch.is_empty() {
        &tree.head
    } else {
        &tree.branch
    };
    fingerprint(&[&tree.path, branch, &base.name, mode.name()])
}

#[derive(Default, Clone, Debug, Serialize, Deserialize)]
#[serde(default)]
pub struct History {
    marks: BTreeSet<String>,
    selected: Option<String>,
    pinned: Option<(String, String)>,
    pub flat: bool,
}

impl History {
    pub fn load(scope: &str) -> Result<Self> {
        let value = host::storage::get(&format!("{HISTORY}{scope}"))?;
        Ok(value
            .and_then(|v| serde_json::from_str(&v).ok())
            .unwrap_or_default())
    }

    pub fn save(&self, scope: &str) -> Result<()> {
        let value = serde_json::to_string(self).map_err(|e| e.to_string())?;
        host::storage::set(&format!("{HISTORY}{scope}"), &value)
    }

    pub fn pinned(&self) -> Option<(&str, &str)> {
        let (base, head) = self.pinned.as_ref()?;
        (nonzero(base) && nonzero(head)).then_some((base, head))
    }

    pub fn clear() -> Result<()> {
        for key in host::storage::keys(HISTORY)? {
            host::storage::delete(&key)?;
        }
        Ok(())
    }
}

pub struct Review {
    pub snapshot: Snapshot,
    pub history: History,
    identities: Vec<String>,
    paths: Vec<String>,
    pub visible: Vec<usize>,
    pub selected: Option<usize>,
    pub query: String,
    pub pending_only: bool,
    pub revision: u32,
    pub collapsed: BTreeSet<String>,
}

impl Review {
    pub fn new(snapshot: Snapshot, mut history: History) -> Self {
        let identities: Vec<_> = snapshot.changes.iter().map(Change::identity).collect();
        let paths: Vec<_> = snapshot
            .changes
            .iter()
            .map(|c| fingerprint(&[&c.path]))
            .collect();
        let current: BTreeSet<_> = identities.iter().collect();
        history.marks.retain(|id| current.contains(id));
        history.pinned = (snapshot.mode == Mode::Committed)
            .then(|| (snapshot.base.oid.clone(), snapshot.tree.head.clone()));
        let selected = paths
            .iter()
            .position(|path| history.selected.as_ref() == Some(path));
        let mut review = Self {
            snapshot,
            history,
            identities,
            paths,
            visible: Vec::new(),
            selected,
            query: String::new(),
            pending_only: false,
            revision: 1,
            collapsed: BTreeSet::new(),
        };
        review.rebuild();
        review
    }

    pub fn replace(&mut self, snapshot: Snapshot) {
        let mut newer = Self::new(snapshot, self.history.clone());
        newer.query = self.query.clone();
        newer.pending_only = self.pending_only;
        newer.collapsed = std::mem::take(&mut self.collapsed);
        newer.revision = self.revision.wrapping_add(1);
        newer.rebuild();
        *self = newer;
    }

    pub fn current(&self) -> Option<&Change> {
        self.selected.map(|i| &self.snapshot.changes[i])
    }

    pub fn comparison(&self, i: usize) -> &str {
        &self.identities[i]
    }

    pub fn row_key(&self, i: usize) -> &str {
        &self.paths[i]
    }

    pub fn by_row(&self, key: &str) -> Option<usize> {
        self.visible
            .iter()
            .copied()
            .find(|&i| self.row_key(i) == key)
    }

    pub fn locate(&mut self, key: &str) -> Result<()> {
        let i = self
            .visible
            .iter()
            .copied()
            .find(|&i| self.comparison(i) == key)
            .ok_or(Error::Stale)?;
        for (prefix, _) in self.snapshot.changes[i].path.match_indices('/') {
            self.collapsed
                .remove(&folder_key(&self.snapshot.changes[i].path[..prefix]));
        }
        self.select(Some(i));
        Ok(())
    }

    pub fn select(&mut self, index: Option<usize>) {
        self.selected = index;
        if let Some(i) = index {
            self.history.selected = Some(self.paths[i].clone());
        }
    }

    pub fn marked(&self, index: usize) -> bool {
        self.history.marks.contains(self.comparison(index))
    }

    pub fn reviewed(&self) -> usize {
        self.history.marks.len()
    }

    pub fn position(&self) -> Option<usize> {
        self.selected
            .and_then(|i| self.visible.binary_search(&i).ok())
    }

    pub fn step(&mut self, delta: isize) {
        let next = self
            .position()
            .map_or(0, |i| i.saturating_add_signed(delta));
        if let Some(i) = self.visible.get(next) {
            self.select(Some(*i));
        }
    }

    pub fn search(&mut self, query: &str) {
        self.query = query.chars().take(256).collect();
        self.changed();
    }

    pub fn filter(&mut self) {
        self.pending_only = !self.pending_only;
        self.changed();
    }

    pub fn toggle(&mut self, expected: &str) -> Result<()> {
        let i = self.selected.ok_or(Error::Stale)?;
        if expected != self.comparison(i) || !self.snapshot.changes[i].can_mark() {
            return Err(Error::Stale);
        }
        if !self.history.marks.remove(expected) {
            self.history.marks.insert(expected.to_owned());
        }
        self.changed();
        Ok(())
    }

    pub fn reset(&mut self) {
        self.history = History::default();
        self.pending_only = false;
        self.changed();
    }

    fn changed(&mut self) {
        self.revision = self.revision.wrapping_add(1);
        self.rebuild();
    }

    fn rebuild(&mut self) {
        let needle = self.query.trim().to_lowercase();
        let matches = |path: &str| {
            let path = path.to_lowercase();
            path.contains(&needle) || path.replace('/', ".").contains(&needle)
        };
        self.visible = self
            .snapshot
            .changes
            .iter()
            .enumerate()
            .filter_map(|(i, c)| {
                if (self.pending_only && self.marked(i))
                    || !(needle.is_empty()
                        || matches(&c.path)
                        || c.previous.as_deref().is_some_and(matches))
                {
                    return None;
                }
                Some(i)
            })
            .collect();
        // When marking removes the current row, continue forward in the
        // filtered list. At the end, keep the last remaining file selected.
        let pick = self
            .selected
            .and_then(|i| {
                let rank = self.visible.partition_point(|&j| j < i);
                self.visible.get(rank).or_else(|| self.visible.last())
            })
            .or_else(|| self.visible.first())
            .copied();
        self.select(pick);
    }
}

pub fn folder_key(path: &str) -> String {
    format!("d-{}", fingerprint(&[path]))
}
