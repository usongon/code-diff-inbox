//! Links the released OpenIDEA ide-host as a dependency. See openidea/README.md.
//! Only the UI and editor workspace are test doubles. The installed package,
//! Wasmtime, capability and approval checks, storage and Git executable are real.
use ide_host::plugins::{Consent, PluginEvent, PluginHost, PluginWorkspace};
use ide_plugin::review::{ReviewReply as Reply, ReviewRequest as Request, ReviewTarget};
use ide_plugin::{HostError, Invocation, Limits, Prompt, ViewEvent};
use serde_json::{Value, json};
use std::{
    fs,
    path::{Path, PathBuf},
    process::Command,
    sync::{Arc, Mutex, mpsc},
    time::Duration,
};

const ID: &str = "usongon.code-diff-inbox";
struct Workspace(PathBuf);

impl PluginWorkspace for Workspace {
    fn projects(&self) -> Vec<PathBuf> {
        vec![self.0.clone()]
    }
    fn project_of(&self, _: &str) -> Option<PathBuf> {
        Some(self.0.clone())
    }
    fn trusted(&self, root: &Path) -> bool {
        root == self.0
    }
    fn repositories(&self, root: &Path) -> Result<ide_vcs::Repos, HostError> {
        ide_vcs::Repos::discover(root, &|_| false).map_err(|e| HostError::Failed(e.message))
    }
    fn buffer_text(&self, _: &Path) -> Option<String> {
        Some("unsaved".into())
    }
    fn document(&self, _: &Path) -> Option<(u64, String)> {
        None
    }
    fn apply_edits(
        &self,
        _: &Path,
        _: u64,
        _: &[ide_core::TextEdit],
        _: bool,
    ) -> Result<u64, HostError> {
        panic!("a review cannot change a document");
    }
    fn publish_diagnostics(
        &self,
        _: &str,
        _: &Path,
        _: Vec<ide_core::Diagnostic>,
    ) -> Result<(), HostError> {
        unreachable!()
    }
}

fn git(root: &Path, args: &[&str]) {
    let output = Command::new("git")
        .current_dir(root)
        .env(
            "GIT_CONFIG_GLOBAL",
            if cfg!(windows) { "NUL" } else { "/dev/null" },
        )
        .env("GIT_CONFIG_NOSYSTEM", "1")
        .args(args)
        .output()
        .unwrap();
    assert!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
}

#[test]
fn installed_package_roundtrip() {
    let package = PathBuf::from(std::env::var_os("INBOX_PACKAGE").expect("set INBOX_PACKAGE"));
    let tmp = tempfile::tempdir().unwrap();
    let dir = tmp.path().canonicalize().unwrap();
    let root = dir.join("test project");
    fs::create_dir_all(root.join("src")).unwrap();
    git(&root, &["init", "-q", "-b", "main"]);
    git(&root, &["config", "user.name", "Test"]);
    git(&root, &["config", "user.email", "tests@example.invalid"]);
    let path = root.join("src/code.ts");
    fs::write(&path, "const n = 1;\n").unwrap();
    git(&root, &["add", "."]);
    git(&root, &["commit", "-qm", "base"]);
    git(&root, &["switch", "-qc", "agent/one"]);
    fs::write(&path, "const n = 2;\n").unwrap();
    git(&root, &["commit", "-qam", "edit"]);
    fs::write(&path, "const n = 3;\n").unwrap();
    fs::write(root.join("new.txt"), "only on disk\n").unwrap();
    let other = dir.join("linked project");
    git(
        &root,
        &[
            "worktree",
            "add",
            "-qb",
            "agent/two",
            other.to_str().unwrap(),
            "main",
        ],
    );
    fs::write(other.join("src/code.ts"), "const n = 7;\n").unwrap();
    git(&other, &["commit", "-qam", "sibling"]);
    fs::write(other.join("src/code.ts"), "const n = 8;\n").unwrap();
    let (tx, rx) = mpsc::channel();
    let rx = Mutex::new(rx);
    let events = Arc::new(Mutex::new(Vec::new()));
    let sink = {
        let events = events.clone();
        move |_: Option<&str>, e: PluginEvent| {
            if let PluginEvent::PromptRequested {
                prompt_id,
                prompt: Prompt::QuickPick { items, .. },
                ..
            } = &e
            {
                tx.send((prompt_id.clone(), items.clone())).unwrap();
            }
            events.lock().unwrap().push(e);
        }
    };
    let plugin_dir = dir.join("plugins");
    let host = PluginHost::new(plugin_dir.clone(), Arc::new(sink), Limits::default()).unwrap();
    host.set_workspace(Some(Arc::new(Workspace(root.clone()))));
    host.load_all();
    host.startup_finished();
    let signed = std::env::var_os("INBOX_INDEX");
    let unpacked = if let Some(index) = &signed {
        // No requests to the public registry. Exercise publisher verification,
        // package lookup, download and unpack from a disposable local index.
        let index = PathBuf::from(index).canonicalize().unwrap();
        assert_eq!(index.parent(), package.canonicalize().unwrap().parent());
        host.set_market_url(Some(index.to_str().unwrap().to_owned()));
        let listing = host.refresh_market().unwrap();
        assert!(
            listing
                .iter()
                .any(|entry| entry.entry.id == ID && entry.compatible)
        );
        host.download_market_plugin(ID).unwrap()
    } else {
        host.unpack_package(&package).unwrap()
    };
    let preview = host.preview_install(&unpacked).unwrap();
    assert_eq!(preview.id, ID);
    assert_eq!(preview.unsigned, signed.is_none());
    assert_eq!(
        preview.publisher.as_deref(),
        signed.as_ref().map(|_| "usongon")
    );
    assert!(preview.needs_consent);
    assert!(preview.warnings.is_empty(), "{:?}", preview.warnings);
    let mut caps = Vec::new();
    for cap in &preview.capabilities {
        assert!(!cap.optional && cap.reason.is_some());
        assert!(cap.reason_locales.contains_key("zh-CN"));
        caps.push(cap.id.as_str());
    }
    caps.sort();
    assert_eq!(caps, ["process:git", "project.read", "storage", "vcs.read"]);
    let installed = host
        .install_from_dir(&unpacked, &Consent::default())
        .unwrap();
    assert!(installed.error.is_none(), "{:?}", installed.error);
    let inv = || Invocation {
        client: Some("main".into()),
        workspace_root: Some(root.clone()),
        ..Invocation::default()
    };
    let choose = |label: &str, action: &dyn Fn() -> String| {
        std::thread::scope(|scope| {
            let rx = &rx;
            let host = &host;
            let worker = scope.spawn(move || {
                let (id, items) = rx
                    .lock()
                    .unwrap()
                    .recv_timeout(Duration::from_secs(5))
                    .unwrap();
                let answer = items
                    .iter()
                    .find(|item| item.label == label || item.key == label);
                let key = answer.map(|item| vec![item.key.clone()]);
                assert!(host.answer_prompt(&id, key));
                assert!(answer.is_some(), "missing picker option {label}");
            });
            let result = action();
            worker.join().unwrap();
            result
        })
    };
    let run = |command: &str| {
        events.lock().unwrap().clear();
        host.run_command(ID, command, None, inv()).unwrap();
        events
            .lock()
            .unwrap()
            .iter()
            .rev()
            .find_map(|event| match event {
                PluginEvent::OpenWebTab { tab, .. } => Some(tab.key.clone()),
                _ => None,
            })
            .expect("command should open a keyed tab")
    };
    let send = |key: &str, msg: Value| {
        events.lock().unwrap().clear();
        host.view_event(
            ID,
            "inbox",
            ViewEvent::TabMessage {
                key: key.into(),
                text: msg.to_string(),
            },
            inv(),
        )
        .unwrap();
        events
            .lock()
            .unwrap()
            .iter()
            .rev()
            .find_map(|event| match event {
                PluginEvent::WebTabMessage {
                    key: target,
                    message,
                    ..
                } if target == key => {
                    assert!(
                        !message.contains("const n"),
                        "web page must not receive source text"
                    );
                    Some(serde_json::from_str::<Value>(message).unwrap())
                }
                _ => None,
            })
            .expect("missing tab message")
    };
    let call = |view: &str, id: &str, request| {
        host.review(
            ID,
            view,
            id.into(),
            request,
            host.review_window("main").unwrap(),
            root.clone(),
        )
    };
    let mount = |view: &str| {
        let Reply::Mounted(id) = call(view, "", Request::Open).unwrap() else {
            panic!("missing review mount")
        };
        let Reply::Model(model) = call(view, &id, Request::Render).unwrap() else {
            panic!("missing review model")
        };
        let row = model
            .rows
            .iter()
            .find(|row| row.file.as_ref().is_some_and(|f| f.name == "src/code.ts"))
            .unwrap();
        let target = ReviewTarget {
            row_key: row.item.key.clone(),
            comparison_key: row.file.as_ref().unwrap().comparison_key.clone(),
        };
        (id, target, model)
    };
    let committed = run("committed");
    let status = send(&committed, json!({"action":"ready"}));
    assert_eq!(status["total"], 1, "{status}");
    assert_eq!(status["reply"], "ready");
    assert_eq!(status["source"], true);
    let opened = send(
        &committed,
        json!({"action":"source", "revision":1, "selected": status["selected"]}),
    );
    assert!(opened["error"].is_null(), "{opened}");
    assert!(
        events.lock().unwrap().iter().any(|event| {
            matches!(event, PluginEvent::EditorOpen { path: p, .. } if p.0 == path)
        })
    );
    let settings = send(&committed, json!({"action":"settings","revision":1}));
    assert!(settings["error"].is_null(), "{settings}");
    assert!(events.lock().unwrap().iter().any(|event| {
        matches!(event, PluginEvent::OpenSettings { page: Some(p), .. } if p == "#base")
    }));
    let first = format!("tab:inbox:1:{committed}");
    let (a, target, model) = mount(&first);
    assert!(model.directory);
    assert_eq!(model.rows.len(), 2);
    let Reply::Diff(diff) = call(&first, &a, Request::Preview(target.clone())).unwrap() else {
        panic!("no text preview")
    };
    assert_eq!(diff.left.as_deref(), Some("const n = 1;\n"));
    assert_eq!(diff.right.as_deref(), Some("const n = 2;\n"));
    let Reply::Opened { diff: expanded, .. } =
        call(&first, &a, Request::Activate(target.clone())).unwrap()
    else {
        panic!("no detached diff")
    };
    assert_eq!(expanded, diff);
    call(&first, &a, Request::CollapseAll).unwrap();
    call(&first, &a, Request::Locate(target.comparison_key.clone())).unwrap();
    call(&first, &a, Request::GroupByDirectory(false)).unwrap();
    let Reply::Model(flat) = call(&first, &a, Request::Render).unwrap() else {
        panic!("expected a flat file list");
    };
    assert!(!flat.directory);
    assert_eq!(flat.rows.len(), 1);
    assert_eq!(flat.rows[0].item.key, target.row_key);
    let linked = choose("agent/two", &|| run("worktree"));
    assert_ne!(committed, linked);
    let status = send(&linked, json!({"action":"ready"}));
    assert_eq!(status["branch"], "agent/two", "{status}");
    assert_eq!(status["source"], false);
    let view = format!("tab:inbox:1:{linked}");
    let (linked_id, linked_file, _) = mount(&view);
    let Reply::Diff(diff) = call(&view, &linked_id, Request::Preview(linked_file.clone())).unwrap()
    else {
        panic!("missing preview of linked commit");
    };
    assert_eq!(diff.right.as_deref(), Some("const n = 7;\n"));
    call(&view, &linked_id, Request::Close).unwrap();
    let blocked = send(
        &linked,
        json!({"action":"source", "revision":1, "selected":linked_file.comparison_key}),
    );
    assert!(blocked["error"].is_string());
    assert!(
        !events
            .lock()
            .unwrap()
            .iter()
            .any(|e| matches!(e, PluginEvent::EditorOpen { .. }))
    );
    let switch = send(&linked, json!({"action":"disk", "revision":1}));
    assert!(switch["error"].is_null(), "{switch}");
    let linked_disk = events
        .lock()
        .unwrap()
        .iter()
        .find_map(|e| match e {
            PluginEvent::OpenWebTab { tab, .. } => Some(tab.key.clone()),
            _ => None,
        })
        .unwrap();
    assert_ne!(linked_disk, linked);
    let view = format!("tab:inbox:1:{linked_disk}");
    let (linked_id, linked_file, _) = mount(&view);
    let Reply::Diff(diff) = call(&view, &linked_id, Request::Preview(linked_file)).unwrap() else {
        panic!("missing preview of linked disk file");
    };
    assert_eq!(diff.right.as_deref(), Some("const n = 8;\n"));
    call(&view, &linked_id, Request::Close).unwrap();
    let disk = run("disk");
    assert_ne!(committed, disk);
    let status = send(&disk, json!({"action":"ready"}));
    assert_eq!(status["total"], 2, "{status}");
    let second = format!("tab:inbox:1:{disk}");
    let (b, disk_file, _) = mount(&second);
    call(
        &second,
        &b,
        Request::Tree(ViewEvent::Select {
            key: disk_file.row_key.clone(),
        }),
    )
    .unwrap();
    fs::write(&path, "const n = 4;\n").unwrap();
    let Reply::Diff(frozen) = call(&second, &b, Request::Preview(disk_file.clone())).unwrap()
    else {
        panic!("no disk preview")
    };
    assert_eq!(frozen.right.as_deref(), Some("const n = 3;\n"));
    let mark = json!({"action":"mark","revision":1,"selected":disk_file.comparison_key});
    let progress = send(&disk, mark.clone());
    assert_eq!(progress["reviewed"], 1, "{progress}");
    let stale = send(&disk, mark);
    assert!(stale["error"].is_string());
    assert_eq!(stale["reviewed"], 1);
    assert!(call(&second, &b, Request::Preview(disk_file.clone())).is_err());
    call(&second, &b, Request::Close).unwrap();
    let progress = send(&disk, json!({"action":"refresh","revision":2}));
    assert_eq!(progress["reviewed"], 0, "{progress}");
    let latest = format!("tab:inbox:3:{disk}");
    let (c, new_file, _) = mount(&latest);
    assert_ne!(new_file.comparison_key, disk_file.comparison_key);
    let Reply::Diff(updated) = call(&latest, &c, Request::Preview(new_file)).unwrap() else {
        panic!("no latest preview")
    };
    assert_eq!(updated.right.as_deref(), Some("const n = 4;\n"));
    call(&latest, &c, Request::Close).unwrap();
    let none = send(
        &disk,
        json!({"action":"search","revision":3,"query":"missing"}),
    );
    assert_eq!(none["count"], 0);
    assert!(none["selected"].is_null());
    let hit = send(
        &disk,
        json!({"action":"search","revision":4,"query":"SRC.code"}),
    );
    assert_eq!(hit["count"], 1);
    assert_eq!(hit["file"], "src/code.ts");
    let hit = send(
        &disk,
        json!({"action":"mark","revision":5,"selected":hit["selected"]}),
    );
    assert_eq!(hit["reviewed"], 1);
    let pending = send(&disk, json!({"action":"filter","revision":6}));
    assert_eq!(pending["count"], 0);
    let remaining = send(&disk, json!({"action":"search","revision":7,"query":""}));
    assert_eq!(remaining["count"], 1);
    assert_eq!(remaining["file"], "new.txt");
    let marked = send(
        &committed,
        json!({"action":"mark","revision":1,"selected":target.comparison_key}),
    );
    assert_eq!(marked["reviewed"], 1);
    call(&first, &a, Request::Close).unwrap();
    host.view_event(
        ID,
        "inbox",
        ViewEvent::TabClosed {
            key: committed.clone(),
        },
        inv(),
    )
    .unwrap();
    git(&root, &["commit", "-qam", "new head"]);
    assert_eq!(run("committed"), committed);
    let resumed = send(&committed, json!({"action":"ready"}));
    assert_eq!(resumed["reviewed"], 1, "{resumed}");
    assert_eq!(resumed["resumed"], true);
    let (d, again, _) = mount(&first);
    assert_eq!(again, target);
    call(&first, &d, Request::Close).unwrap();
    let clear = || {
        host.run_command(ID, "clear", None, inv()).unwrap();
        String::new()
    };
    choose("no", &clear);
    assert_eq!(send(&committed, json!({"action":"ready"}))["reviewed"], 1);
    choose("yes", &clear);
    assert_eq!(send(&committed, json!({"action":"ready"}))["reviewed"], 0);
    assert_eq!(send(&disk, json!({"action":"ready"}))["reviewed"], 0);
    assert_eq!(fs::read_to_string(path).unwrap(), "const n = 4;\n");
}
