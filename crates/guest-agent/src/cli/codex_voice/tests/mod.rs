use super::*;
use crate::cli::tests::runtime_for_command_test;
use crate::env::Framework;

const FIRST: &str = "11111111-1111-4111-8111-111111111111";
const SECOND: &str = "22222222-2222-4222-8222-222222222222";

#[tokio::test]
async fn voice_is_attached_in_order_and_held_until_the_run_ends() -> io::Result<()> {
    let fixture = tempfile::tempdir()?;
    let launcher = fixture.path().join("okou");
    std::fs::write(
        &launcher,
        r#"#!/bin/sh
set -eu
test "$1 $2 $4" = "web download-file --out"
printf '%s' "$3" > "$5"
echo '{"mimetype":"audio/wav"}'
"#,
    )?;
    std::fs::set_permissions(&launcher, std::fs::Permissions::from_mode(0o700))?;
    let env = Default::default();
    let mut runtime = runtime_for_command_test(Framework::Codex, "", "", &env);
    runtime.openai_model = "gpt-6.3-astra".into();
    let voice = VoiceInput {
        file_ids: vec![FIRST.into(), SECOND.into()],
        transcribe_prompt: "transcribe these clips".into(),
    };
    let prompt = "context\ntranscribe these clips\nnext request";
    let mut inputs = CodexInputs::new(&runtime, None);
    inputs.launcher = launcher.to_str().unwrap();
    let input = inputs.prepare(prompt, Some(&voice)).await;
    assert_eq!(
        input[0],
        text_input(&format!("context\n{NATIVE_PROMPT}\nnext request"))
    );
    assert_eq!(input.as_array().unwrap().len(), 3);
    let first_path = Path::new(input[1]["path"].as_str().unwrap());
    assert_eq!(
        inputs.prepare(prompt, None).await,
        json!([text_input(prompt)])
    );
    for (i, id) in [(1, FIRST), (2, SECOND)] {
        assert_eq!(input[i]["type"], "localAudio");
        let path = Path::new(input[i]["path"].as_str().unwrap());
        assert_eq!(path.extension().unwrap(), "wav");
        assert_eq!(std::fs::read_to_string(path)?, id);
    }
    drop(inputs);
    assert!(!first_path.exists());

    runtime.openai_model = "gpt-6.2-astra".into();
    let mut older = CodexInputs::new(&runtime, None);
    older.launcher = launcher.to_str().unwrap();
    assert_eq!(
        older.prepare(prompt, Some(&voice)).await,
        json!([text_input(prompt)])
    );
    Ok(())
}

#[tokio::test]
async fn voice_keeps_the_whole_transcription_request_on_download_failure() {
    let env = Default::default();
    let mut runtime = runtime_for_command_test(Framework::Codex, "", "", &env);
    let voice = VoiceInput {
        file_ids: vec![FIRST.into(), SECOND.into()],
        transcribe_prompt: "transcribe".into(),
    };
    runtime.openai_model = "gpt-6.3-astra".into();
    let mut inputs = CodexInputs::new(&runtime, None);
    inputs.launcher = "/bin/false";
    let prompt = "transcribe\nadditional text";
    assert_eq!(
        inputs.prepare(prompt, Some(&voice)).await,
        json!([text_input(prompt)])
    );
}
