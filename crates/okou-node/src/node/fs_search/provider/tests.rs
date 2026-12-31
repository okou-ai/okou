use super::*;
use std::fs;

fn workspace(revision: u64) -> Scope {
    Scope {
        revision,
        mounts: None,
        truncated: false,
    }
}

fn listing(names: &[&str]) -> Directory {
    Directory {
        rules: vec![],
        entries: names
            .iter()
            .map(|name| Child {
                name: name.to_string(),
                directory: None,
            })
            .collect(),
        truncated: false,
    }
}

fn paths(result: &SearchResult) -> Vec<&str> {
    result.items.iter().map(|item| item.path.as_str()).collect()
}

#[tokio::test]
async fn valid_rules_survive_invalid_utf8_on_both_hosts() {
    let Some(temp) = search_test_dir() else {
        return;
    };
    let root = temp.path();
    let rules = b"*.bak\n\xff\n*.log\n";
    fs::write(root.join(".gitignore"), rules).unwrap();
    for name in ["one.bak", "two.log", "note"] {
        fs::write(root.join(name), "").unwrap();
    }
    let native = Arc::new(WorkspaceFileIndex::default())
        .search(root, "", 10)
        .await
        .unwrap();
    assert_eq!(paths(&native), ["note"]);
    assert!(native.truncated);
    let provider = ProviderIndex::new(2)
        .search(
            "/mount",
            "",
            10,
            workspace(1),
            |_| {
                let page: Directory = serde_json::from_value(serde_json::json!({
                    "entries": [{"name":"one.bak"}, {"name":"two.log"}, {"name":"note"}],
                    "rules": [{"distance":0, "git":true, "base64":STANDARD.encode(rules)}],
                    "truncated":false,
                }))
                .unwrap();
                Ok(Some(page))
            },
            || Ok(()),
        )
        .unwrap();
    assert_eq!(provider, native);
}

// Feed the same real tree to the native walker and a provider that can only
// read a directory by its handle. Only the first query may enumerate it.
#[tokio::test]
async fn provider_matches_native_walk_and_ranking_across_queries() {
    let Some(temp) = search_test_dir() else {
        return;
    };
    let root = temp.path();
    for dir in ["empty", "ignored", "build", "only-logs", "src", "other"] {
        fs::create_dir(root.join(dir)).unwrap();
    }
    for (name, text) in [
        (
            ".gitignore",
            "\u{feff}*.log\nignored/\n/src/local.txt\n!.selected",
        ),
        (".ignore", "drop.txt"),
        ("out.log", ""),
        ("note.txt", ""),
        ("notebook.md", ""),
        (".selected", ""),
        ("ignored/secret", ""),
        ("build/compiled", ""),
        ("only-logs/test.log", ""),
        ("src/.gitignore", "!keep.log\n!drop.txt\n/nested.txt"),
        ("src/nested.txt", ""),
        ("src/keep.log", ""),
        ("src/local.txt", ""),
        ("src/drop.txt", ""),
        ("src/note.txt", ""),
        ("other/note.txt", ""),
        ("src/中文测试.md", ""),
        ("src/task-🚀.md", ""),
        ("src/net-tools", ""),
    ] {
        fs::write(root.join(name), text).unwrap();
    }
    let native = Arc::new(WorkspaceFileIndex::default());
    let provider = ProviderIndex::new(2);
    let mut handles = vec![root.to_owned()];
    for (query, limit) in [
        ("", 100),
        ("note.txt", 1),
        ("NOTE", 5),
        ("ntt", 7),
        ("中测", 10),
        ("🚀", 5),
        ("src/", 4),
        ("  ", 1),
        ("missing", 5),
    ] {
        let actual = provider
            .search(
                "/mount",
                query,
                limit,
                workspace(1),
                |id| {
                    assert_eq!(query, "");
                    let dir = handles.get(id).unwrap().clone();
                    assert!(!dir.ends_with("ignored") && !dir.ends_with("build"));
                    let mut page = listing(&[]);
                    for entry in fs::read_dir(dir).unwrap() {
                        let path = entry.unwrap().path();
                        let name = path.file_name().unwrap().to_str().unwrap().to_owned();
                        if matches!(name.as_str(), ".gitignore" | ".ignore") {
                            page.rules.push(RuleFile {
                                distance: 0,
                                git: name == ".gitignore",
                                base64: STANDARD.encode(fs::read(&path).unwrap()),
                            });
                        }
                        let directory = path.is_dir().then(|| {
                            handles.push(path);
                            handles.len() - 1
                        });
                        page.entries.push(Child { name, directory });
                    }
                    Ok(Some(page))
                },
                || Ok(()),
            )
            .unwrap();
        assert_eq!(
            actual,
            native.search(root, query, limit).await.unwrap(),
            "{query}"
        );
        if query.is_empty() {
            assert_eq!(
                paths(&actual),
                [
                    ".selected",
                    "note.txt",
                    "notebook.md",
                    "other",
                    "src",
                    "other/note.txt",
                    "src/keep.log",
                    "src/net-tools",
                    "src/note.txt",
                    "src/task-🚀.md",
                    "src/中文测试.md"
                ]
            );
        }
    }
}

#[test]
fn inherited_rules_are_relative_to_their_own_directory() {
    let result = ProviderIndex::new(2)
        .search(
            "~/mount/src",
            "",
            10,
            workspace(1),
            |_| {
                let mut page = listing(&["ignore", "pass"]);
                page.rules.push(RuleFile {
                    distance: 1,
                    git: true,
                    base64: STANDARD.encode("/src/ignore"),
                });
                Ok(Some(page))
            },
            || Ok(()),
        )
        .unwrap();
    assert_eq!(paths(&result), ["pass"]);
}

fn home(revision: u64) -> Scope {
    Scope {
        mounts: Some(
            ["m2", "m1"]
                .into_iter()
                .map(|mount| Mount {
                    mount: mount.to_owned(),
                    name: "Reports".into(),
                })
                .collect(),
        ),
        ..workspace(revision)
    }
}

#[test]
fn home_matches_labels_but_returns_distinct_mounts_and_rechecks_warm_grants() {
    let index = ProviderIndex::new(2);
    let result = index
        .search(
            "/",
            "Reports",
            10,
            home(1),
            |_| Ok(Some(listing(&["note"]))),
            || Ok(()),
        )
        .unwrap();
    assert_eq!(paths(&result), ["m1", "m2", "m1/note", "m2/note"]);
    assert!(!result.truncated);
    let result = index
        .search("~", "note", 1, home(1), |_| panic!("warm index"), || Ok(()))
        .unwrap();
    assert_eq!(paths(&result), ["m1/note"]);
    assert!(!result.truncated);
    let denied = index.search(
        "~/",
        "note",
        1,
        home(1),
        |_| panic!("warm index"),
        || Err(Error::PermissionDenied),
    );
    assert!(matches!(denied, Err(Error::PermissionDenied)));
    let changed = Scope {
        mounts: Some(vec![Mount {
            mount: "m2".into(),
            name: "Receipts".into(),
        }]),
        ..workspace(2)
    };
    let result = index
        .search(
            "/",
            "Receipts",
            10,
            changed,
            |_| Ok(Some(listing(&["new"]))),
            || Ok(()),
        )
        .unwrap();
    assert_eq!(paths(&result), ["m2", "m2/new"]);
}

#[test]
fn an_incomplete_mount_does_not_hide_results_from_the_next_mount() {
    let index = ProviderIndex::new(2);
    let result = index
        .search(
            "~",
            "note",
            10,
            home(1),
            |id| {
                Ok(Some(if id == 0 {
                    Directory {
                        truncated: true,
                        ..listing(&[])
                    }
                } else {
                    listing(&["note"])
                }))
            },
            || Ok(()),
        )
        .unwrap();
    assert_eq!(paths(&result), ["m1/note"]);
    assert!(result.truncated);
}

#[test]
fn budget_exhaustion_below_requested_count_survives_a_cache_hit() {
    let index = ProviderIndex::new(2);
    let first = index
        .search(
            "/",
            "note",
            10,
            home(1),
            |id| Ok((id == 0).then(|| listing(&["note"]))),
            || Ok(()),
        )
        .unwrap();
    assert_eq!(paths(&first), ["m2/note"]);
    assert!(first.truncated);
    let next = index
        .search(
            "~",
            "nomatch",
            8,
            home(1),
            |_| panic!("warm index"),
            || Ok(()),
        )
        .unwrap();
    assert!(next.items.is_empty() && next.truncated);
}

#[test]
fn a_scan_started_before_commit_cannot_replace_the_fresh_snapshot() {
    let index = ProviderIndex::new(2);
    index
        .search(
            "/m1",
            "",
            10,
            workspace(1),
            |_| {
                index.retain_mounts(&["m2".into()]);
                let fresh = index.search(
                    "/m1",
                    "",
                    10,
                    workspace(1),
                    |_| Ok(Some(listing(&["new"]))),
                    || Ok(()),
                )?;
                assert_eq!(paths(&fresh), ["new"]);
                Ok(Some(listing(&["old"])))
            },
            || Ok(()),
        )
        .unwrap();
    let cached = index
        .search(
            "/m1",
            "",
            10,
            workspace(1),
            |_| panic!("warm index"),
            || Ok(()),
        )
        .unwrap();
    assert_eq!(paths(&cached), ["new"]);
}

#[test]
fn late_scan_cannot_publish_after_revocation_or_a_newer_scan() {
    for revision in [1, 2] {
        let index = ProviderIndex::new(2);
        let late = index.search(
            "/mount",
            "",
            10,
            workspace(1),
            |_| {
                let next = index
                    .search(
                        "/mount",
                        "",
                        10,
                        workspace(revision),
                        |_| Ok(Some(listing(&["current"]))),
                        || Ok(()),
                    )
                    .unwrap();
                assert_eq!(paths(&next), ["current"]);
                Ok(Some(listing(&["old"])))
            },
            || Ok(()),
        );
        if revision == 2 {
            assert!(matches!(late, Err(Error::PermissionDenied)));
        }
        let result = index
            .search(
                "/mount",
                "",
                10,
                workspace(revision),
                |_| panic!("warm index"),
                || Ok(()),
            )
            .unwrap();
        assert_eq!(paths(&result), ["current"]);
    }
}

#[test]
fn revoked_scan_does_not_populate_a_cache() {
    let index = ProviderIndex::new(2);
    let result = index.search(
        "/mount",
        "",
        10,
        workspace(1),
        |_| Ok(Some(listing(&["old"]))),
        || Err(Error::PermissionDenied),
    );
    assert!(matches!(result, Err(Error::PermissionDenied)));
    let current = index
        .search(
            "/mount",
            "",
            10,
            workspace(1),
            |_| Ok(Some(listing(&["current"]))),
            || Ok(()),
        )
        .unwrap();
    assert_eq!(paths(&current), ["current"]);
}

#[test]
fn stale_and_evicted_snapshots_are_rebuilt_by_the_request() {
    let index = ProviderIndex::new(2);
    let query = |root, file| {
        index
            .search(
                root,
                "",
                10,
                workspace(1),
                |_| Ok(Some(listing(&[file]))),
                || Ok(()),
            )
            .unwrap()
    };
    assert_eq!(paths(&query("/first", "old")), ["old"]);
    {
        let mut state = index.state.lock().unwrap();
        let entry = state.1.entries.get_mut(Path::new("/first")).unwrap();
        let snapshot = Arc::get_mut(entry.snapshot.as_mut().unwrap()).unwrap();
        snapshot.built_at -= STALE_AFTER + Duration::from_secs(1);
    }
    assert_eq!(paths(&query("/first", "fresh")), ["fresh"]);
    query("/second", "other");
    assert_eq!(paths(&query("/first", "unused")), ["fresh"]);
    query("/third", "another");
    assert_eq!(paths(&query("/second", "rebuilt")), ["rebuilt"]);
}
