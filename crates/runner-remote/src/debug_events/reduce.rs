use std::cmp::Reverse;

use serde_json::{Value, json, value::RawValue};

use super::EventMetadata;

const EVENT_DATA_MAX_BYTES: usize = 900_000;
const TRUNCATED: &str = "[truncated]";
const SUFFIX: &str = "\n\n[truncated]";

pub(super) fn event_data(
    raw: &RawValue,
    metadata: &EventMetadata,
) -> serde_json::Result<Option<Box<RawValue>>> {
    if raw.get().len() <= EVENT_DATA_MAX_BYTES {
        return Ok(None);
    }
    let reduction = json!({
        "reason": "field_size_limit",
        "originalBytes": raw.get().len(),
        "budgetBytes": EVENT_DATA_MAX_BYTES,
    });
    let mut event: serde_json::Map<String, Value> = serde_json::from_str(raw.get())?;
    event.insert("axiomReduction".into(), reduction.clone());
    let mut excess = serde_json::to_vec(&event)?
        .len()
        .saturating_sub(EVENT_DATA_MAX_BYTES);
    let mut strings = Vec::new();
    for (key, value) in &mut event {
        if !matches!(key.as_str(), "type" | "axiomReduction") {
            collect_strings(value, &mut strings);
        }
    }
    strings.sort_unstable_by_key(|text| Reverse(text.len()));
    for text in strings {
        if excess == 0 {
            break;
        }
        let original = encoded_bytes(text);
        if original <= TRUNCATED.len() {
            continue;
        }
        let target = original.saturating_sub(excess);
        let suffix_bytes = encoded_bytes(SUFFIX);
        if target > suffix_bytes {
            let mut retained = 0;
            let max = target - suffix_bytes;
            let mut cut = 0;
            for (index, character) in text.char_indices() {
                let bytes = if character.is_ascii() {
                    encoded_byte(character as u8)
                } else {
                    character.len_utf8()
                };
                if retained + bytes > max {
                    break;
                }
                retained += bytes;
                cut = index + character.len_utf8();
            }
            text.truncate(cut);
            text.push_str(SUFFIX);
            excess = excess.saturating_sub(original - retained - suffix_bytes);
        } else {
            *text = TRUNCATED.to_owned();
            excess = excess.saturating_sub(original - TRUNCATED.len());
        }
    }
    if excess == 0 {
        return serde_json::value::to_raw_value(&event).map(Some);
    }
    serde_json::value::to_raw_value(&json!({
        "type": metadata.event_type,
        "sequenceNumber": metadata.sequence_number,
        "axiomReduction": reduction,
    }))
    .map(Some)
}

fn collect_strings<'a>(value: &'a mut Value, strings: &mut Vec<&'a mut String>) {
    match value {
        Value::String(text) if text.len() > TRUNCATED.len() => strings.push(text),
        Value::Array(values) => values
            .iter_mut()
            .for_each(|value| collect_strings(value, strings)),
        Value::Object(values) => values
            .values_mut()
            .for_each(|value| collect_strings(value, strings)),
        _ => (),
    }
}

fn encoded_bytes(text: &str) -> usize {
    text.bytes().map(encoded_byte).sum()
}

fn encoded_byte(byte: u8) -> usize {
    match byte {
        b'"' | b'\\' | b'\x08' | b'\t' | b'\n' | b'\x0c' | b'\r' => 2,
        0..=31 => 6,
        _ => 1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reduces_escaped_utf8_and_keeps_the_canonical_fields() {
        let original = json!({
            "type": "item.completed",
            "sequenceNumber": 7,
            "item": {"output": "\n\"语🪶\\".repeat(95_000)}
        });
        let raw = serde_json::value::to_raw_value(&original).unwrap();
        assert!(raw.get().len() > EVENT_DATA_MAX_BYTES);
        let metadata = serde_json::from_str(raw.get()).unwrap();
        let reduced = event_data(&raw, &metadata).unwrap().unwrap();
        assert!(reduced.get().len() <= EVENT_DATA_MAX_BYTES);
        let event: Value = serde_json::from_str(reduced.get()).unwrap();
        assert_eq!(event["type"], "item.completed");
        assert_eq!(event["sequenceNumber"], 7);
        let output = event["item"]["output"].as_str().unwrap();
        assert!(output.len() > 100_000);
        assert!(output.ends_with(SUFFIX));
        assert_eq!(event["axiomReduction"]["originalBytes"], raw.get().len());
    }
}
