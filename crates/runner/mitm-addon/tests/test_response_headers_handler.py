"""Tests for the mitm addon responseheaders hook."""

import pytest
from mitmproxy.test import tutils

import flow_metadata_keys as metadata_keys
import mitm_addon
import response_streaming
from tests.flow_helpers import header_map, response_stream


class TestResponseHeadersHandler:
    """Tests for the responseheaders() hook contract."""

    @pytest.mark.parametrize(
        "connector", [None, "gamma"], ids=["ordinary", "unregistered-connector"]
    )
    def test_forwards_and_counts_chunks(self, real_flow, connector):
        flow = real_flow(with_response=False, host="api.example.com")
        flow.response = tutils.tresp(
            status_code=200, headers=header_map({"content-type": "application/json"})
        )
        if connector:
            flow.metadata[metadata_keys.FIREWALL_NAME] = connector
            flow.metadata[metadata_keys.FIREWALL_BILLABLE] = True

        mitm_addon.responseheaders(flow)

        stream = response_stream(flow)
        assert response_streaming.streamed_response_size(flow) == 0
        assert stream(b"abc") == b"abc"
        assert stream(b"defg") == b"defg"
        assert stream(b"") == b""
        assert response_streaming.streamed_response_size(flow) == 7

    def test_no_response_is_noop(self, real_flow):
        """Flow without response should not raise."""
        flow = real_flow(with_response=False, host="api.example.com")
        flow.response = None

        mitm_addon.responseheaders(flow)

        assert metadata_keys.RESPONSE_STREAM_STATE not in flow.metadata
