"""Google Cloud Code / Gemini GenerateContent JSON and SSE usage extraction tests."""

import json

import pytest

import usage
from usage.json_selective import JSON_INTEGER_VALUE_LIMIT_EXCEEDED
from usage.quantities import MAX_USAGE_QUANTITY


def _inspect_json(payload: dict | bytes) -> usage.ModelJsonResponseInspection:
    inspector = usage.create_model_json_response_inspector("google_generate_content")
    body = payload if isinstance(payload, bytes) else json.dumps(payload).encode()
    inspector.feed(body)
    return inspector.finish()


class TestGoogleGenerateContentJsonUsage:
    """Tests for bounded JSON usage extraction on Cloud Code and Gemini payloads."""

    def test_extracts_wrapped_cloud_code_usage_with_cache_thoughts_and_tool_prompt(self):
        result = _inspect_json(
            {
                "response": {
                    "candidates": [{"content": {"role": "model", "parts": [{"text": "ok"}]}}],
                    "usageMetadata": {
                        "promptTokenCount": 120,
                        "cachedContentTokenCount": 40,
                        "toolUsePromptTokenCount": 15,
                        "candidatesTokenCount": 30,
                        "thoughtsTokenCount": 10,
                        "totalTokenCount": 175,
                    },
                    "modelVersion": "gemini-4-neon",
                    "responseId": "resp-cloud-1",
                },
                "traceId": "trace-1",
            }
        )

        assert result.usage_error is None
        assert result.usage == {
            "tokens.input": 95,
            "tokens.cache_read": 40,
            "tokens.output": 40,
            "model": "gemini-4-neon",
            "message_id": "resp-cloud-1",
        }

    def test_extracts_unwrapped_gemini_usage_without_fabricating_absent_cache_categories(self):
        result = _inspect_json(
            {
                "candidates": [{"finishReason": "STOP"}],
                "usageMetadata": {
                    "promptTokenCount": 12,
                    "candidatesTokenCount": 4,
                    "totalTokenCount": 16,
                },
            }
        )

        assert result.usage_error is None
        assert result.usage == {
            "tokens.input": 12,
            "tokens.output": 4,
        }

    def test_extracts_explicit_zero_and_thoughts_only_output(self):
        zero = _inspect_json(
            {
                "response": {
                    "usageMetadata": {
                        "promptTokenCount": 0,
                        "candidatesTokenCount": 0,
                        "totalTokenCount": 0,
                    }
                }
            }
        )
        assert zero.usage_error is None
        assert zero.usage == {"tokens.input": 0, "tokens.output": 0}

        thoughts_only = _inspect_json(
            {
                "usageMetadata": {
                    "promptTokenCount": 20,
                    "thoughtsTokenCount": 7,
                }
            }
        )
        assert thoughts_only.usage_error is None
        assert thoughts_only.usage == {"tokens.input": 20, "tokens.output": 7}

    @pytest.mark.parametrize(
        "payload",
        [
            {"candidates": [{"finishReason": "STOP"}]},
            {"response": {"usageMetadata": None}},
            {"response": {"usageMetadata": {}}},
            {"error": {"code": 429, "message": "quota exhausted"}},
        ],
    )
    def test_missing_or_empty_usage_metadata_returns_none_without_error(self, payload):
        result = _inspect_json(payload)
        assert result.usage is None
        assert result.usage_error is None

    def test_overlapping_cached_tokens_clamp_and_flag_incomplete_partition(self):
        result = _inspect_json(
            {
                "response": {
                    "usageMetadata": {
                        "promptTokenCount": 100,
                        "cachedContentTokenCount": 150,
                        "toolUsePromptTokenCount": 20,
                        "candidatesTokenCount": 5,
                    }
                }
            }
        )

        assert result.usage_error is None
        assert result.usage == {
            "tokens.input": 20,
            "tokens.cache_read": 100,
            "tokens.output": 5,
            "input_partition_incomplete": True,
        }

    def test_cached_tokens_without_prompt_tokens_reports_parse_error(self):
        result = _inspect_json(
            {
                "response": {
                    "usageMetadata": {
                        "cachedContentTokenCount": 10,
                        "candidatesTokenCount": 5,
                    }
                }
            }
        )

        assert result.usage is None
        assert result.usage_error is not None

    @pytest.mark.parametrize(
        "usage_metadata",
        [
            {"promptTokenCount": MAX_USAGE_QUANTITY, "toolUsePromptTokenCount": 1},
            {
                "promptTokenCount": MAX_USAGE_QUANTITY,
                "cachedContentTokenCount": 100,
                "toolUsePromptTokenCount": 1,
            },
            {"candidatesTokenCount": MAX_USAGE_QUANTITY, "thoughtsTokenCount": 1},
            {"promptTokenCount": MAX_USAGE_QUANTITY + 1},
        ],
    )
    def test_quantity_and_combined_sum_overflow_fail_explicitly(self, usage_metadata):
        result = _inspect_json({"response": {"usageMetadata": usage_metadata}})

        assert result.usage is None
        assert result.usage_error == JSON_INTEGER_VALUE_LIMIT_EXCEEDED

    def test_envelope_selection_keeps_wrapped_and_unwrapped_fields_separate(self):
        non_object_wrapper = _inspect_json(
            {
                "response": None,
                "usageMetadata": {"promptTokenCount": 14, "candidatesTokenCount": 6},
            }
        )
        assert non_object_wrapper.usage_error is None
        assert non_object_wrapper.usage == {"tokens.input": 14, "tokens.output": 6}

        wrapped_without_usage = _inspect_json(
            {
                "response": {},
                "usageMetadata": {"promptTokenCount": 14, "candidatesTokenCount": 6},
            }
        )
        assert wrapped_without_usage.usage is None
        assert wrapped_without_usage.usage_error is None

    def test_bytewise_feed_steps_match_whole_document(self):
        inspector = usage.create_model_json_response_inspector("google_generate_content")
        body = json.dumps(
            {
                "response": {
                    "usageMetadata": {
                        "promptTokenCount": 60,
                        "cachedContentTokenCount": 20,
                        "candidatesTokenCount": 9,
                        "thoughtsTokenCount": 3,
                    },
                    "modelVersion": "gemini-4-neon",
                    "responseId": "resp-step",
                }
            }
        ).encode()
        for offset in range(0, len(body), 5):
            list(inspector.feed_steps(body[offset : offset + 5]))
        result = inspector.finish()

        assert result.usage_error is None
        assert result.usage == {
            "tokens.input": 40,
            "tokens.cache_read": 20,
            "tokens.output": 12,
            "model": "gemini-4-neon",
            "message_id": "resp-step",
        }


class TestGoogleGenerateContentSseUsage:
    """Tests for incremental SSE extraction on Cloud Code and Gemini streams."""

    def test_reconciles_multi_chunk_cloud_code_stream_without_double_counting_cache(self):
        observations: list[tuple[dict, bool]] = []
        errors: list[tuple[str, str]] = []
        done_calls = 0

        def on_done() -> None:
            nonlocal done_calls
            done_calls += 1

        scanner, accumulator = usage.create_google_generate_content_sse_usage_extractor(
            on_parse_error=lambda event, err: errors.append((event, err)),
            on_usage=lambda snapshot, terminal: observations.append((dict(snapshot), terminal)),
            on_done=on_done,
        )

        frames = [
            {
                "response": {
                    "candidates": [{"content": {"role": "model", "parts": [{"text": "think"}]}}],
                    "usageMetadata": {
                        "promptTokenCount": 1000,
                        "cachedContentTokenCount": 800,
                        "thoughtsTokenCount": 12,
                    },
                    "modelVersion": "gemini-4-neon",
                    "responseId": "resp-1",
                }
            },
            {
                "response": {
                    "candidates": [{"content": {"role": "model", "parts": [{"text": "hi"}]}}],
                    "usageMetadata": {
                        "promptTokenCount": 1000,
                        "candidatesTokenCount": 5,
                        "thoughtsTokenCount": 20,
                    },
                }
            },
            {
                "response": {
                    "candidates": [{"finishReason": "STOP"}],
                    "usageMetadata": {
                        "promptTokenCount": 1000,
                        "cachedContentTokenCount": 800,
                        "candidatesTokenCount": 15,
                        "thoughtsTokenCount": 20,
                    },
                    "responseId": "resp-1",
                }
            },
        ]
        stream = b"".join(b"data: " + json.dumps(frame).encode() + b"\n\n" for frame in frames)
        scanner.feed(stream)
        scanner.finish()

        assert errors == []
        assert done_calls == 0
        assert accumulator == {
            "tokens.input": 200,
            "tokens.cache_read": 800,
            "tokens.output": 35,
            "model": "gemini-4-neon",
            "message_id": "resp-1",
        }
        assert [terminal for _, terminal in observations] == [False, False, True]
        assert observations[1][0]["tokens.input"] == 200
        assert observations[1][0]["tokens.cache_read"] == 800
        assert observations[1][0]["tokens.output"] == 25
        assert observations[1][0]["message_id"] == "resp-1"

    @pytest.mark.parametrize(
        ("frame", "expected_terminal"),
        [
            ({"candidates": [{"finishReason": "MAX_TOKENS"}]}, True),
            ({"promptFeedback": {"blockReason": "SAFETY"}}, True),
            ({"candidates": [{"finishReason": "FINISH_REASON_UNSPECIFIED"}]}, False),
            ({"promptFeedback": {"blockReason": "BLOCK_REASON_UNSPECIFIED"}}, False),
        ],
    )
    def test_terminal_signal_distinguishes_concrete_and_unspecified_reasons(
        self, frame, expected_terminal
    ):
        done_calls = 0

        def on_done() -> None:
            nonlocal done_calls
            done_calls += 1

        scanner, accumulator = usage.create_google_generate_content_sse_usage_extractor(
            on_done=on_done,
        )
        # Trailing frame without blank-line terminator verifies scanner.finish().
        scanner.feed(b"data: " + json.dumps(frame).encode() + b"\n")
        scanner.finish()

        assert accumulator == {}
        assert done_calls == int(expected_terminal)

    def test_response_id_latching_late_id_suppression_and_conflict_reporting(self):
        # Case 1: responseId on an initial non-usage chunk carries onto the usage chunk.
        observations: list[tuple[dict, bool]] = []
        scanner, accumulator = usage.create_google_generate_content_sse_usage_extractor(
            on_usage=lambda snapshot, terminal: observations.append((dict(snapshot), terminal)),
        )
        scanner.feed(
            b'data: {"response":{"responseId":"resp-early"}}\n\n'
            b'data: {"response":{"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":2},'
            b'"candidates":[{"finishReason":"STOP"}]}}\n\n'
        )
        scanner.finish()
        assert accumulator["message_id"] == "resp-early"
        assert observations[-1][1] is True

        # Case 2: flow-scoped observation without responseId ignores a late responseId.
        scanner_late, acc_late = usage.create_google_generate_content_sse_usage_extractor()
        scanner_late.feed(
            b'data: {"usageMetadata":{"promptTokenCount":10}}\n\n'
            b'data: {"responseId":"resp-late","usageMetadata":'
            b'{"promptTokenCount":10,"candidatesTokenCount":3}}\n\n'
        )
        scanner_late.finish()
        assert "message_id" not in acc_late
        assert acc_late["tokens.output"] == 3

        # Case 3: conflicting responseId surfaces to on_usage without mutating accumulator
        # or letting the foreign response satisfy terminal completion.
        conflict_obs: list[tuple[dict, bool]] = []
        conflict_done = 0

        def on_conflict_done() -> None:
            nonlocal conflict_done
            conflict_done += 1

        scanner_conflict, acc_conflict = usage.create_google_generate_content_sse_usage_extractor(
            on_usage=lambda snapshot, terminal: conflict_obs.append((dict(snapshot), terminal)),
            on_done=on_conflict_done,
        )
        scanner_conflict.feed(
            b'data: {"responseId":"resp-a","usageMetadata":'
            b'{"promptTokenCount":10,"candidatesTokenCount":2}}\n\n'
            b'data: {"responseId":"resp-b","candidates":[{"finishReason":"STOP"}],'
            b'"usageMetadata":{"promptTokenCount":99,"candidatesTokenCount":99}}\n\n'
            b'data: {"responseId":"resp-c","candidates":[{"finishReason":"STOP"}]}\n\n'
        )
        scanner_conflict.finish()
        assert acc_conflict == {
            "tokens.input": 10,
            "tokens.output": 2,
            "message_id": "resp-a",
        }
        assert conflict_obs[1] == (
            {"tokens.input": 99, "tokens.output": 99, "message_id": "resp-b"},
            False,
        )
        assert conflict_done == 0

    def test_malformed_or_overflow_frame_preserves_prior_accepted_usage(self):
        errors: list[tuple[str, str]] = []
        scanner, accumulator = usage.create_google_generate_content_sse_usage_extractor(
            on_parse_error=lambda event, err: errors.append((event, err)),
        )
        overflow = json.dumps(
            {
                "response": {
                    "usageMetadata": {
                        "candidatesTokenCount": MAX_USAGE_QUANTITY,
                        "thoughtsTokenCount": 1,
                    }
                }
            }
        ).encode()
        scanner.feed(
            b'data: {"response":{"usageMetadata":'
            b'{"promptTokenCount":30,"candidatesTokenCount":7}}}\n\n'
            b"data: {invalid\n\n"
            b"data: " + overflow + b"\n\n"
        )
        scanner.finish()

        assert accumulator == {"tokens.input": 30, "tokens.output": 7}
        assert len(errors) == 2
        assert errors[1][1] == JSON_INTEGER_VALUE_LIMIT_EXCEEDED
