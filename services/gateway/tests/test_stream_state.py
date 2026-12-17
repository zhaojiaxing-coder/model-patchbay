"""GW-4: only the first pre-content failure can switch providers."""
import pytest

from app.execution.streaming.lifecycle import StreamLifecycle


@pytest.mark.parametrize(
    ("visible", "already_retried", "allowed"),
    [(False, False, True), (False, True, False), (True, False, False), (True, True, False)],
)
def test_retry_decision(visible, already_retried, allowed):
    state = StreamLifecycle()
    if already_retried:
        assert state.start_fallback()
    assert state.observe_delta(visible) is visible
    assert state.start_fallback() is allowed
    assert not state.start_fallback()


def test_first_visible_delta_and_terminal_are_unique():
    state = StreamLifecycle()
    assert not state.observe_delta(False)
    assert state.observe_delta(True)
    assert not state.observe_delta(True)
    assert state.take_terminal()
    assert not state.take_terminal()
    assert not state.start_fallback()
    assert state.end_label == "visible"


@pytest.mark.parametrize(("sent", "label"), [(True, "empty"), (False, "cancel")])
def test_empty_and_cancelled_streams(sent, label):
    state = StreamLifecycle()
    if sent:
        assert state.take_terminal()
        assert not state.start_fallback()
    assert state.end_label == label
