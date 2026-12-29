use super::ActiveInputReaders;
use runner_types::ids::RunId;

#[test]
fn retiring_a_reader_preserves_its_replacement() {
    let readers = ActiveInputReaders::default();
    let run = RunId::new_v4();
    let mut first = readers.register(run);
    let mut replacement = readers.register(run);
    readers.wake(&[run]);
    assert!(!first.pending.borrow_and_update().has_changed());
    assert!(replacement.pending.borrow_and_update().has_changed());
    drop(first);
    readers.wake(&[run]);
    assert!(replacement.pending.borrow_and_update().has_changed());
    drop(replacement);
    assert!(readers.by_run.lock().unwrap().is_empty());
}
