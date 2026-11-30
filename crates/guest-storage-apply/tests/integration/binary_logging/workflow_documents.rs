use super::BinaryLoggingFixture;
use serde_json::json;
use std::fs;

#[test]
fn binary_attributes_workflow_documents_without_downloads() {
    for (mount_name, declaration, expected) in [
        ("ordinary", Some("ordinary"), None),
        (
            "copy--wf-source",
            Some("copy--wf-source"),
            Some(("0", true)),
        ),
        ("copy--wf-source", Some("source"), Some(("1", true))),
        ("copy--wf-source", None, Some(("0", false))),
    ] {
        let fixture = BinaryLoggingFixture::new("workflow-document-attribution").unwrap();
        let root = fixture.dir.path().join(mount_name);
        fs::create_dir(&root).unwrap();
        let document = root.join("SKILL.md");
        if let Some(name) = declaration {
            fs::write(
                &document,
                format!("---\nname: {name}\ndescription: fixture\n---\n\nPreserved body.\n"),
            )
            .unwrap();
        }
        let manifest = json!({
            "storageMounts": [{
                "mountPath": root,
                "name": "workflow",
                "versionId": "same-version",
                "cached": true
            }]
        });
        let result = fixture
            .run_manifest_stdin(&serde_json::to_vec(&manifest).unwrap())
            .unwrap();
        assert_eq!(result.status.success(), expected.is_none_or(|(_, ok)| ok));
        let ops = fixture.ops_entries().unwrap();
        assert!(
            ops.iter()
                .any(|op| op["action_type"] == "guest_storage_apply_task_count_0")
        );
        let mut documents = ops
            .iter()
            .filter(|op| op["action_type"] == "guest_storage_apply_workflow_documents");
        if let Some((rewrites, success)) = expected {
            let observation = documents.next().expect("Workflow document phase");
            assert_eq!(observation["reason"], "1");
            assert_eq!(observation["outcome"], rewrites);
            assert_eq!(observation["success"], success);
            assert!(observation["error"].is_null());
        }
        assert!(documents.next().is_none());
        if declaration.is_some() {
            let contents = fs::read_to_string(document).unwrap();
            assert!(contents.contains(&format!("name: {mount_name}\n")));
            assert!(contents.ends_with("Preserved body.\n"));
        }
    }
}
