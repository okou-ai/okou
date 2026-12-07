use super::*;
use serde_json::json;

use crate::cli::session_output::test_channel;

fn drain_chunks(
    rx: &mut tokio::sync::mpsc::Receiver<crate::cli::session_output::SessionOutputChunk>,
) -> Vec<(String, String)> {
    let mut chunks = Vec::new();
    while let Ok(chunk) = rx.try_recv() {
        chunks.push((chunk.run_event_id, chunk.delta));
    }
    chunks
}

#[test]
fn streams_text_delta_and_attaches_matching_run_event_id_on_assistant_record() {
    let (sender, mut rx) = test_channel(16, "run-1");
    let mut preview = ClaudeTextPreview::new(sender);

    preview.observe_stream_event(&json!({
        "type": "stream_event",
        "parent_tool_use_id": null,
        "api_message_id": "msg_1",
        "event": {
            "type": "message_start",
            "message": { "id": "msg_1", "role": "assistant" }
        }
    }));
    preview.observe_stream_event(&json!({
        "type": "stream_event",
        "parent_tool_use_id": null,
        "api_message_id": "msg_1",
        "event": {
            "type": "content_block_delta",
            "index": 0,
            "delta": { "type": "thinking_delta", "thinking": "hidden" }
        }
    }));
    preview.observe_stream_event(&json!({
        "type": "stream_event",
        "parent_tool_use_id": null,
        "api_message_id": "msg_1",
        "event": {
            "type": "content_block_delta",
            "index": 1,
            "delta": { "type": "text_delta", "text": "Hello " }
        }
    }));
    preview.observe_stream_event(&json!({
        "type": "stream_event",
        "parent_tool_use_id": null,
        "api_message_id": "msg_1",
        "event": {
            "type": "content_block_delta",
            "index": 1,
            "delta": { "type": "text_delta", "text": "world!" }
        }
    }));

    let mut thinking_event = json!({
        "type": "assistant",
        "parent_tool_use_id": null,
        "message": {
            "id": "msg_1",
            "content": [{ "type": "thinking", "thinking": "hidden" }]
        }
    });
    preview.attach_run_event_ids(&mut thinking_event);
    assert!(
        thinking_event
            .pointer("/message/content/0/runEventId")
            .is_none()
    );

    let mut text_event = json!({
        "type": "assistant",
        "parent_tool_use_id": null,
        "message": {
            "id": "msg_1",
            "content": [{ "type": "text", "text": "Hello world!" }]
        }
    });
    preview.attach_run_event_ids(&mut text_event);

    let run_event_id = text_event
        .pointer("/message/content/0/runEventId")
        .and_then(Value::as_str)
        .expect("assistant text block should receive runEventId");
    let chunks = drain_chunks(&mut rx);
    assert_eq!(
        chunks,
        vec![
            (run_event_id.to_string(), "Hello ".to_string()),
            (run_event_id.to_string(), "world!".to_string()),
        ]
    );
    assert!(preview.messages.is_empty());
}

#[test]
fn falls_back_to_message_start_id_when_api_message_id_is_absent() {
    let (sender, mut rx) = test_channel(16, "run-1");
    let mut preview = ClaudeTextPreview::new(sender);

    preview.observe_stream_event(&json!({
        "type": "stream_event",
        "event": {
            "type": "message_start",
            "message": { "id": "msg_fallback" }
        }
    }));
    preview.observe_stream_event(&json!({
        "type": "stream_event",
        "event": {
            "type": "content_block_delta",
            "index": 0,
            "delta": { "type": "text_delta", "text": "Hi" }
        }
    }));

    let mut assistant = json!({
        "type": "assistant",
        "message": {
            "id": "msg_fallback",
            "content": [{ "type": "text", "text": "Hi" }]
        }
    });
    preview.attach_run_event_ids(&mut assistant);

    let run_event_id = assistant
        .pointer("/message/content/0/runEventId")
        .and_then(Value::as_str)
        .expect("fallback message id should link preview and durable block");
    assert_eq!(
        drain_chunks(&mut rx),
        vec![(run_event_id.to_string(), "Hi".to_string())]
    );
}

#[test]
fn ignores_subagent_stream_events_and_assistant_records() {
    let (sender, mut rx) = test_channel(16, "run-1");
    let mut preview = ClaudeTextPreview::new(sender);

    preview.observe_stream_event(&json!({
        "type": "stream_event",
        "parent_tool_use_id": "toolu_subagent_1",
        "api_message_id": "msg_sub",
        "event": {
            "type": "content_block_delta",
            "index": 0,
            "delta": { "type": "text_delta", "text": "subagent text" }
        }
    }));
    let mut sub_assistant = json!({
        "type": "assistant",
        "parent_tool_use_id": "toolu_subagent_1",
        "message": {
            "id": "msg_sub",
            "content": [{ "type": "text", "text": "subagent text" }]
        }
    });
    preview.attach_run_event_ids(&mut sub_assistant);

    assert!(drain_chunks(&mut rx).is_empty());
    assert!(
        sub_assistant
            .pointer("/message/content/0/runEventId")
            .is_none()
    );
}

#[test]
fn pairs_multiple_text_blocks_in_block_index_order() {
    let (sender, mut rx) = test_channel(16, "run-1");
    let mut preview = ClaudeTextPreview::new(sender);

    preview.observe_stream_event(&json!({
        "type": "stream_event",
        "api_message_id": "msg_multi",
        "event": {
            "type": "content_block_delta",
            "index": 1,
            "delta": { "type": "text_delta", "text": "First block" }
        }
    }));
    preview.observe_stream_event(&json!({
        "type": "stream_event",
        "api_message_id": "msg_multi",
        "event": {
            "type": "content_block_delta",
            "index": 3,
            "delta": { "type": "text_delta", "text": "Second block" }
        }
    }));

    let mut assistant = json!({
        "type": "assistant",
        "message": {
            "id": "msg_multi",
            "content": [
                { "type": "text", "text": "First block" },
                { "type": "tool_use", "id": "t1", "name": "Read", "input": {} },
                { "type": "text", "text": "Second block" }
            ]
        }
    });
    preview.attach_run_event_ids(&mut assistant);

    let first_id = assistant
        .pointer("/message/content/0/runEventId")
        .and_then(Value::as_str)
        .expect("first text block id");
    let second_id = assistant
        .pointer("/message/content/2/runEventId")
        .and_then(Value::as_str)
        .expect("second text block id");
    assert_ne!(first_id, second_id);
    assert!(assistant.pointer("/message/content/1/runEventId").is_none());
    assert_eq!(
        drain_chunks(&mut rx),
        vec![
            (first_id.to_string(), "First block".to_string()),
            (second_id.to_string(), "Second block".to_string()),
        ]
    );
}

#[test]
fn evicts_oldest_abandoned_messages_at_capacity() {
    let (sender, _rx) = test_channel(64, "run-1");
    let mut preview = ClaudeTextPreview::new(sender);

    for i in 0..(MAX_TRACKED_MESSAGES + 4) {
        preview.observe_stream_event(&json!({
            "type": "stream_event",
            "api_message_id": format!("msg_{i}"),
            "event": {
                "type": "content_block_delta",
                "index": 0,
                "delta": { "type": "text_delta", "text": "x" }
            }
        }));
    }

    assert_eq!(preview.messages.len(), MAX_TRACKED_MESSAGES);
    assert!(!preview.messages.contains_key("msg_0"));
    assert!(
        preview
            .messages
            .contains_key(&format!("msg_{}", MAX_TRACKED_MESSAGES + 3))
    );
}
