use super::BinaryLoggingFixture;
use guest_contracts::storage_manifest::TARGET_UNAVAILABLE_EXIT_CODE;
use serde_json::{Value, json};
use std::{fs, io, path::Path};

#[test]
fn binary_attributes_workflow_documents_without_downloads() {
    for (mount_name, declaration, expected) in [
        ("ordinary", "ordinary", None),
        ("copy--wf-source", "copy--wf-source", Some("0")),
        ("copy--wf-source", "source", Some("1")),
    ] {
        let fixture = BinaryLoggingFixture::new("workflow-document-attribution").unwrap();
        let root = fixture.dir.path().join(mount_name);
        let manifest = json!({
            "storageMounts": [cached_workflow(&root, Some(declaration)).unwrap()]
        });
        let result = fixture
            .run_manifest_stdin(&serde_json::to_vec(&manifest).unwrap())
            .unwrap();
        assert!(result.status.success(), "{result:?}");
        let ops = fixture.ops_entries().unwrap();
        assert!(
            ops.iter()
                .any(|op| op["action_type"] == "guest_storage_apply_task_count_0")
        );
        let mut documents = ops
            .iter()
            .filter(|op| op["action_type"] == "guest_storage_apply_workflow_documents");
        if let Some(rewrites) = expected {
            let observation = documents.next().expect("Workflow document phase");
            assert_eq!(observation["reason"], "1");
            assert_eq!(observation["outcome"], rewrites);
            assert_eq!(observation["success"], true);
            assert!(observation["error"].is_null());
        }
        assert!(documents.next().is_none());
        let contents = fs::read_to_string(root.join("SKILL.md")).unwrap();
        assert!(contents.contains(&format!("name: {mount_name}\n")));
        assert!(contents.ends_with("Preserved body.\n"));
    }
}

#[test]
fn binary_attributes_workflow_documents_through_first_failure() {
    let fixture = BinaryLoggingFixture::new("workflow-document-batch-failure").unwrap();
    let root = fixture.dir.path();
    let rewritten = root.join("copy--wf-source");
    let pending = root.join("pending--wf-source");
    let manifest = json!({
        "storageMounts": [
            cached_workflow(&root.join("ordinary"), Some("ordinary")).unwrap(),
            cached_workflow(&rewritten, Some("source")).unwrap(),
            cached_workflow(&root.join("missing--wf-source"), None).unwrap(),
            cached_workflow(&pending, Some("source")).unwrap()
        ]
    });
    let pending_document = pending.join("SKILL.md");
    let pending_before = fs::read(&pending_document).unwrap();
    let result = fixture
        .run_manifest_stdin(&serde_json::to_vec(&manifest).unwrap())
        .unwrap();
    assert_eq!(result.status.code(), Some(TARGET_UNAVAILABLE_EXIT_CODE));

    let ops = fixture.ops_entries().unwrap();
    let mut documents = ops
        .iter()
        .filter(|op| op["action_type"] == "guest_storage_apply_workflow_documents");
    let observation = documents.next().expect("Workflow document phase");
    assert_eq!(observation["reason"], "2");
    assert_eq!(observation["outcome"], "1");
    assert_eq!(observation["success"], false);
    assert!(observation["error"].is_null());
    assert!(documents.next().is_none());

    let contents = fs::read_to_string(rewritten.join("SKILL.md")).unwrap();
    assert!(contents.contains("name: copy--wf-source\n"));
    assert_eq!(fs::read(pending_document).unwrap(), pending_before);
}

fn cached_workflow(root: &Path, declaration: Option<&str>) -> io::Result<Value> {
    fs::create_dir(root)?;
    if let Some(name) = declaration {
        fs::write(
            root.join("SKILL.md"),
            format!("---\nname: {name}\ndescription: fixture\n---\n\nPreserved body.\n"),
        )?;
    }
    Ok(json!({
        "mountPath": root,
        "name": "workflow",
        "versionId": "same-version",
        "cached": true
    }))
}
