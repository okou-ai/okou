//! Read-only context hook. Never forward a tool payload, permission decision or
//! user prompt to the Guest. Only the Guest can provide the reminder text.
use std::io::{self, Read};
use std::os::unix::net::UnixStream;
use std::time::Duration;

use serde::Deserialize;
use serde_json::{Value, json};

#[derive(Deserialize)]
struct Hook {
    // Grok sends both spellings with different values. Its snake_case
    // field carries the same event name as Claude and Codex.
    hook_event_name: Option<String>,
    #[serde(rename = "hookEventName")]
    native_event_name: Option<String>,
    #[serde(rename = "subagentType")]
    subagent_type: Option<String>,
    agent_id: Option<String>,
    session_id: Option<String>,
    #[serde(rename = "conversationId")]
    conversation_id: Option<String>,
    #[serde(rename = "rootConversationId")]
    root_conversation_id: Option<String>,
}

impl Hook {
    fn main_event(&self) -> Option<&str> {
        let event = self
            .hook_event_name
            .as_deref()
            .or(self.native_event_name.as_deref())?;
        let main = match event {
            "PreInvocation" => {
                self.conversation_id.is_some() && self.conversation_id == self.root_conversation_id
            }
            "UserPromptSubmit" | "PostToolBatch" => self.agent_id.is_none(),
            "PostToolUse" => {
                self.subagent_type.is_none()
                    && (self.agent_id.is_none() || self.agent_id == self.session_id)
            }
            _ => false,
        };
        main.then_some(event)
    }
}

pub(super) fn sample() -> Option<Value> {
    let socket = std::env::var_os(guest_contracts::env::INNER_VOICE_SOCKET_ENV)?;
    let hook: Hook = serde_json::from_reader(io::stdin().lock()).ok()?;
    let event = hook.main_event()?;
    let stream = UnixStream::connect(socket).ok()?;
    stream
        .set_read_timeout(Some(Duration::from_millis(100)))
        .ok()?;
    let mut prompt = String::new();
    stream.take(1025).read_to_string(&mut prompt).ok()?;
    (!prompt.is_empty() && prompt.len() <= 1024).then(|| {
        if event == "PreInvocation" {
            json!({"injectSteps": [{"systemMessage": {"systemMessage": prompt}}]})
        } else {
            json!({"hookSpecificOutput": {"hookEventName": event, "additionalContext": prompt}})
        }
    })
}
