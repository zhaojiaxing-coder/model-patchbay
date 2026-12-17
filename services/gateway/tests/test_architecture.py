"""Static import rules for the gateway. See docs/15-code-structure.md."""

import ast
import sys
from collections.abc import Iterator
from graphlib import TopologicalSorter
from importlib.util import resolve_name
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
SHARED = {"config", "schemas", "enums"}
ALLOWED = {
    "main": {"admission", "execution", "providers", "routing", "ledger", "resilience", "telemetry"},
    "admission": {"ledger"},
    "execution": {"providers", "routing", "ledger", "resilience", "telemetry"},
    "routing": {"providers"},
    "ledger": {"telemetry"},
    "providers": set(),
}


def imports(source: str, package: str) -> Iterator[str]:
    for node in ast.walk(ast.parse(source)):
        if isinstance(node, ast.Import):
            yield from (alias.name for alias in node.names)
        elif isinstance(node, ast.ImportFrom):
            module = resolve_name("." * node.level + (node.module or ""), package)
            for alias in node.names:
                yield f"{module}.{alias.name}"


def allowed(owner: str, target: str) -> bool:
    root, _, name = target.partition(".")
    if root == "eval":
        return False
    if root != "app":
        return True
    if owner == "routing" and name.partition(".")[0] == "providers":
        return name == "providers.base.Provider"
    module = name.split(".")[0]
    return module == owner or module in SHARED or module in ALLOWED.get(owner, set())


def test_gateway_boundaries() -> None:
    graph = TopologicalSorter()
    for path in (ROOT / "app").rglob("*.py"):
        file = path.relative_to(ROOT).with_suffix("")
        owner = file.parts[1]
        package = ".".join(file.parent.parts)
        for target in imports(path.read_text(encoding="utf-8"), package):
            assert allowed(owner, target), f"{file} imports {target}"
            if file.as_posix() == "execution/streaming/lifecycle":
                # GW-4 transitions must stay testable without a provider, DB or HTTP framework.
                assert target.split(".")[0] in sys.stdlib_module_names, target
            if target.startswith("app."):
                other = target.split(".")[1]
                if owner != other:
                    graph.add(owner, other)
    assert set(graph.static_order()) >= {"ledger", "execution", "routing"}


@pytest.mark.parametrize(
    ("owner", "source"),
    [
        ("ledger", "import app.resilience"),
        ("ledger", "from ..execution import completion"),
        ("routing", "from app.providers import FakeProvider"),
        ("routing", "from app import providers"),
        ("providers", "from app import ledger"),
        ("execution", "import eval.runner"),
        ("schemas", "from app.main import create_app"),
    ],
)
def test_forbidden_dependencies(owner: str, source: str) -> None:
    (target,) = imports(source, f"app.{owner}")
    assert not allowed(owner, target)
