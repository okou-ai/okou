use super::*;
use std::process::Stdio;
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, BufReader, Lines};
use tokio::process::ChildStdout;

fn publisher() -> (ClaudeLiveProgress, Lines<BufReader<ChildStdout>>) {
    let mut echo = tokio::process::Command::new("cat")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .unwrap();
    let lines = BufReader::new(echo.stdout.take().unwrap()).lines();
    (ClaudeLiveProgress::new(echo).unwrap(), lines)
}

async fn next(lines: &mut Lines<BufReader<ChildStdout>>) -> Value {
    let line = tokio::time::timeout(Duration::from_secs(3), lines.next_line())
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    serde_json::from_str(&line).unwrap()
}

fn started(task: &str, run: &str, tool_use: &str, description: &str) -> Value {
    json!({"type":"system","subtype":"task_started","task_id":task,"run_id":run,
    "tool_use_id":tool_use,"description":description,"subagent_type":"Explore",
    "task_type":"local_agent","is_backgrounded":false,"prompt":"private"})
}

#[tokio::test]
async fn foreground_subagents_publish_labels_and_lifecycle_only() {
    let (mut progress, mut lines) = publisher();
    progress.observe(
        &json!({"type":"system","subtype":"task_started","task_id":"sh",
    "tool_use_id":"toolu_sh","description":"npm test","task_type":"local_bash"}),
    );
    progress.observe(
        &json!({"type":"system","subtype":"task_started","task_id":"watch",
    "description":"Watcher","task_type":"local_agent","ambient":true}),
    );
    progress.observe(&started("a", "a-1", "toolu_a", "Review routes"));
    progress.observe(&started("b", "b-1", "toolu_b", "Search docs"));
    progress.observe(
        &json!({"type":"system","subtype":"task_progress","task_id":"a",
    "run_id":"a-1","description":"Review routes","last_tool_name":"Bash",
    "usage":{"total_tokens":10,"tool_uses":1,"duration_ms":5}}),
    );
    progress.observe(&json!({"type":"assistant","parent_tool_use_id":"toolu_b",
    "message":{"content":[{"type":"tool_use","id":"toolu_x","name":"Grep","input":{"pattern":"private"}}]}}));

    let active = next(&mut lines).await;
    assert_eq!(
        active,
        json!({"subagents":[
            {"id":0,"name":"Review routes","task":"Explore","status":"running",
            "activity":"command","elapsed":active["subagents"][0]["elapsed"]},
            {"id":1,"name":"Search docs","task":"Explore","status":"running",
            "activity":null,"elapsed":active["subagents"][1]["elapsed"]},
        ]})
    );

    // A subagent's own tool results carry its spawn ID and do not end it.
    progress.observe(&json!({"type":"user","parent_tool_use_id":"toolu_b",
    "message":{"content":[{"type":"tool_result","tool_use_id":"toolu_b","content":"private"}]}}));
    progress.observe(&json!({"type":"user","parent_tool_use_id":null,
    "message":{"content":[
        {"type":"tool_result","tool_use_id":"toolu_sh","content":"private"},
        {"type":"tool_result","tool_use_id":"toolu_a","content":"private"},
    ]}}));
    progress.observe(
        &json!({"type":"system","subtype":"task_notification","task_id":"b",
    "run_id":"b-1","status":"failed","summary":"private","output_file":"/tmp/private"}),
    );
    let done = next(&mut lines).await;
    assert_eq!(done["subagents"][0]["status"], "completed");
    assert_eq!(done["subagents"][0]["activity"], Value::Null);
    assert_eq!(done["subagents"][1]["status"], "failed");
    assert!(!done.to_string().contains("private"));
}

#[tokio::test]
async fn late_frames_from_an_earlier_run_leave_a_resumed_subagent_running() {
    let (mut progress, mut lines) = publisher();
    progress.observe(&started("a", "a-1", "toolu_spawn", "Review routes"));
    progress.observe(&json!({"type":"user","message":{"content":[
        {"type":"tool_result","tool_use_id":"toolu_spawn","is_error":true,"content":"private"}]}}));
    progress.observe(&started("a", "a-2", "toolu_resume", "Review routes"));
    progress.observe(
        &json!({"type":"system","subtype":"task_notification","task_id":"a",
    "run_id":"a-1","status":"completed","summary":"","output_file":""}),
    );
    progress.observe(
        &json!({"type":"system","subtype":"task_progress","task_id":"a",
    "run_id":"a-1","description":"","last_tool_name":"Edit",
    "usage":{"total_tokens":1,"tool_uses":1,"duration_ms":1}}),
    );
    progress.observe(&json!({"type":"user","message":{"content":[
        {"type":"tool_result","tool_use_id":"toolu_spawn","content":""}]}}));
    let resumed = next(&mut lines).await;
    assert_eq!(resumed["subagents"].as_array().unwrap().len(), 1);
    assert_eq!(resumed["subagents"][0]["status"], "running");
    assert_eq!(resumed["subagents"][0]["activity"], Value::Null);

    progress.observe(
        &json!({"type":"system","subtype":"task_notification","task_id":"a",
    "run_id":"a-2","status":"stopped","summary":"","output_file":""}),
    );
    assert_eq!(
        next(&mut lines).await["subagents"][0]["status"],
        "interrupted"
    );
}

fn todo_write(id: &str, parent: Value, todos: Value) -> Value {
    json!({"type":"assistant","parent_tool_use_id":parent,"message":{"content":[
        {"type":"tool_use","id":id,"name":"TodoWrite","input":{"todos":todos}}]}})
}

fn tool_result(id: &str, is_error: bool) -> Value {
    json!({"type":"user","parent_tool_use_id":null,"message":{"content":[
        {"type":"tool_result","tool_use_id":id,"is_error":is_error,"content":"private"}]}})
}

#[tokio::test]
async fn background_launch_acknowledgments_leave_agents_running_until_notification() {
    let (mut progress, mut lines) = publisher();
    let mut background = started("a", "a-1", "toolu_a", "Review routes");
    background["is_backgrounded"] = json!(true);
    progress.observe(&background);
    progress.observe(&tool_result("toolu_a", false));
    progress.observe(&started("b", "b-1", "toolu_b", "Search docs"));
    progress.observe(
        &json!({"type":"system","subtype":"task_updated","task_id":"b",
        "run_id":"b-1","patch":{"is_backgrounded":true}}),
    );
    progress.observe(&tool_result("toolu_b", false));
    progress.observe(
        &json!({"type":"system","subtype":"task_progress","task_id":"b",
        "run_id":"b-1","last_tool_name":"Grep"}),
    );
    let active = next(&mut lines).await;
    assert_eq!(active["subagents"][0]["status"], "running");
    assert_eq!(active["subagents"][1]["status"], "running");
    assert_eq!(active["subagents"][1]["activity"], "search");

    progress.observe(
        &json!({"type":"system","subtype":"task_notification","task_id":"a",
        "run_id":"a-1","status":"completed"}),
    );
    progress.observe(
        &json!({"type":"system","subtype":"task_notification","task_id":"b",
        "run_id":"b-1","status":"failed"}),
    );
    let done = next(&mut lines).await;
    assert_eq!(done["subagents"][0]["status"], "completed");
    assert_eq!(done["subagents"][1]["status"], "failed");
}

#[tokio::test]
async fn accepted_main_thread_todo_lists_replace_the_plan() {
    let (mut progress, mut lines) = publisher();
    let todos = json!([
        {"content":"Read the routes","status":"completed","activeForm":"Reading"},
        {"content":"Fix the handler","status":"in_progress","activeForm":"Fixing"},
        {"content":"Run the tests","status":"pending","activeForm":"Testing"},
    ]);
    progress.observe(&started("a", "a-1", "toolu_a", "Review routes"));
    progress.observe(&todo_write("toolu_t1", Value::Null, todos));
    progress.observe(&todo_write(
        "toolu_sub",
        json!("toolu_a"),
        json!([{"content":"Subagent step","status":"pending","activeForm":""}]),
    ));
    progress.observe(
        &json!({"type":"user","parent_tool_use_id":"toolu_a","message":{"content":[
        {"type":"tool_result","tool_use_id":"toolu_sub","content":""}]}}),
    );
    progress.observe(&tool_result("toolu_t1", false));
    let planned = next(&mut lines).await;
    assert_eq!(
        planned["plan"],
        json!({"steps":[
            {"step":"Read the routes","status":"completed"},
            {"step":"Fix the handler","status":"inProgress"},
            {"step":"Run the tests","status":"pending"},
        ],"truncated":false})
    );
    assert_eq!(planned["subagents"][0]["status"], "running");

    // A rejected call leaves the plan unchanged. An empty list clears it.
    progress.observe(&todo_write(
        "toolu_t2",
        Value::Null,
        json!([{"content":"Rejected","status":"pending","activeForm":""}]),
    ));
    progress.observe(&tool_result("toolu_t2", true));
    progress.observe(
        &json!({"type":"system","subtype":"task_progress","task_id":"a",
    "run_id":"a-1","description":"","last_tool_name":"Bash",
    "usage":{"total_tokens":1,"tool_uses":1,"duration_ms":1}}),
    );
    let kept = next(&mut lines).await;
    assert_eq!(kept["plan"], planned["plan"]);
    assert_eq!(kept["subagents"][0]["activity"], "command");
    progress.observe(&todo_write("toolu_t3", Value::Null, json!([])));
    progress.observe(&tool_result("toolu_t3", false));
    let cleared = next(&mut lines).await;
    assert_eq!(cleared["plan"], json!({"steps":[],"truncated":false}));
    assert_eq!(cleared["subagents"][0]["name"], "Review routes");
}
