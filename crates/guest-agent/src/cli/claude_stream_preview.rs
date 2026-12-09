//! Best-effort transient preview projection for Claude Code `stream_event` text deltas.
//!
//! Claude Code `--include-partial-messages` emits Anthropic SSE frames wrapped
//! in `{"type":"stream_event","event":...}` lines, followed by durable
//! `{"type":"assistant","message":{"id":...,"content":[...]}}` records per
//! completed content block. This module streams `text_delta` frames through the
//! shared fire-and-forget `AssistantTextStream` and attaches the matching
//! `runEventId` onto each durable text block so clients reconcile cleanly.

use std::collections::{BTreeMap, HashMap, VecDeque};

use serde_json::Value;

use super::session_output::{AssistantTextStream, SessionOutputSender};

const MAX_TRACKED_MESSAGES: usize = 16;
const MAX_BLOCKS_PER_MESSAGE: usize = 64;

pub(super) struct ClaudeTextPreview {
    output: SessionOutputSender,
    current_message_id: Option<String>,
    message_order: VecDeque<String>,
    messages: HashMap<String, BTreeMap<usize, AssistantTextStream>>,
}

impl ClaudeTextPreview {
    pub(super) fn new(output: SessionOutputSender) -> Self {
        Self {
            output,
            current_message_id: None,
            message_order: VecDeque::new(),
            messages: HashMap::new(),
        }
    }

    pub(super) fn observe_stream_event(&mut self, event: &Value) {
        if event.get("type").and_then(Value::as_str) != Some("stream_event")
            || is_subagent_event(event)
        {
            return;
        }
        let Some(inner) = event.get("event") else {
            return;
        };
        let Some(inner_type) = inner.get("type").and_then(Value::as_str) else {
            return;
        };

        match inner_type {
            "message_start" => {
                if let Some(message_id) = stream_message_id(event, inner) {
                    self.current_message_id = Some(message_id.to_string());
                }
            }
            "content_block_delta" => {
                if inner.pointer("/delta/type").and_then(Value::as_str) != Some("text_delta") {
                    return;
                }
                let Some(text) = inner
                    .pointer("/delta/text")
                    .and_then(Value::as_str)
                    .filter(|text| !text.is_empty())
                else {
                    return;
                };
                let Some(index) = inner
                    .get("index")
                    .and_then(Value::as_u64)
                    .and_then(|index| usize::try_from(index).ok())
                else {
                    return;
                };
                let Some(message_id) = stream_message_id(event, inner)
                    .or(self.current_message_id.as_deref())
                    .map(str::to_string)
                else {
                    return;
                };

                self.push_delta(&message_id, index, text);
            }
            _ => {}
        }
    }

    pub(super) fn attach_run_event_ids(&mut self, event: &mut Value) {
        if event.get("type").and_then(Value::as_str) != Some("assistant")
            || is_subagent_event(event)
        {
            return;
        }
        let Some(message_id) = event
            .pointer("/message/id")
            .and_then(Value::as_str)
            .filter(|id| !id.is_empty())
            .map(str::to_string)
        else {
            return;
        };
        let Some(blocks) = self.messages.get_mut(&message_id) else {
            return;
        };

        if let Some(content) = event
            .pointer_mut("/message/content")
            .and_then(Value::as_array_mut)
        {
            for block in content {
                let Some(block_obj) = block.as_object_mut() else {
                    continue;
                };
                if block_obj.get("type").and_then(Value::as_str) != Some("text") {
                    continue;
                }
                if !block_obj
                    .get("text")
                    .and_then(Value::as_str)
                    .is_some_and(|text| !text.is_empty())
                {
                    continue;
                }
                let Some((_, stream)) = blocks.pop_first() else {
                    break;
                };
                block_obj.insert(
                    "runEventId".to_string(),
                    Value::String(format!("{}:0", stream.finish())),
                );
            }
        }

        if blocks.is_empty() {
            self.messages.remove(&message_id);
            self.message_order.retain(|id| id != &message_id);
        }
    }

    fn push_delta(&mut self, message_id: &str, index: usize, text: &str) {
        if !self.messages.contains_key(message_id) {
            while self.messages.len() >= MAX_TRACKED_MESSAGES {
                let Some(oldest) = self.message_order.pop_front() else {
                    break;
                };
                self.messages.remove(&oldest);
            }
            self.message_order.push_back(message_id.to_string());
            self.messages
                .insert(message_id.to_string(), BTreeMap::new());
        }
        let Some(blocks) = self.messages.get_mut(message_id) else {
            return;
        };
        if !blocks.contains_key(&index) {
            if blocks.len() >= MAX_BLOCKS_PER_MESSAGE {
                return;
            }
            blocks.insert(index, AssistantTextStream::new(self.output.clone()));
        }
        if let Some(stream) = blocks.get_mut(&index) {
            stream.push(0, text);
        }
    }
}

fn is_subagent_event(event: &Value) -> bool {
    event
        .get("parent_tool_use_id")
        .is_some_and(|value| !value.is_null())
}

fn stream_message_id<'a>(event: &'a Value, inner: &'a Value) -> Option<&'a str> {
    event
        .get("api_message_id")
        .and_then(Value::as_str)
        .filter(|id| !id.is_empty())
        .or_else(|| {
            inner
                .pointer("/message/id")
                .and_then(Value::as_str)
                .filter(|id| !id.is_empty())
        })
}

#[cfg(test)]
mod tests;
