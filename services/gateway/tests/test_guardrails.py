from unittest.mock import patch

import pytest

from app.admission.guardrails import contains_payment_card
from app.schemas import ChatMessage


@pytest.mark.parametrize(
    "parts",
    [
        ["4222222222222"],
        ["4000000000000000006"],
        ["3782 \t822463-\n10005"],
        ["4111", "", " - 11", "11\u00a01111", "1111"],
        ["4111\u20111111\u20101111\uff0d1111"],
        ["４１１１ １１１１ １１１１ １１１１"],
        ["x" * 100_000 + "4111111111111111"],
        ["8" * 100, "123 4111 1111", "1111 1111 456"],
        ["4111111111111112 4111111111111111"],
        ["4111111111111111, 5555555555554444"],
        list("4111111111111111"),
    ],
)
def test_detects_whole_groups_across_messages(parts: list[str]) -> None:
    assert contains_payment_card([ChatMessage(role="system", content=s) for s in parts])


@pytest.mark.parametrize("number", ["4111111111111112", "4111 1111-1111 1112", "378282246310006"])
def test_invalid_checksum(number: str) -> None:
    assert not contains_payment_card([ChatMessage(role="tool", content=number)])


@pytest.mark.parametrize(
    "text",
    [
        "411111111111",
        "41111111111111111234",
        "4111 1111 1111 1111 1234",
        "12344111111111111111",
        pytest.param("9" * 100_000, id="long-number"),
        "41111111,11111111",
        "41111111 reference 11111111",
    ],
)
def test_never_checks_partial_or_out_of_range_numbers(text: str) -> None:
    with patch("app.admission.guardrails._passes_luhn") as check:
        assert not contains_payment_card([ChatMessage(role="user", content=text)])
        check.assert_not_called()
