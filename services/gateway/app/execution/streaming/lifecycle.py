"""GW-4 decisions independent of transport, billing and provider I/O."""

from dataclasses import dataclass
from enum import Enum, auto


class StreamPhase(Enum):
    PRE_CONTENT = auto()
    COMMITTED = auto()
    TERMINATED = auto()


@dataclass
class StreamLifecycle:
    phase: StreamPhase = StreamPhase.PRE_CONTENT
    fallback_used: bool = False
    _visible: bool = False

    def observe_delta(self, visible: bool) -> bool:
        """Return true only at the first visible text or tool argument."""
        if not visible or self.phase != StreamPhase.PRE_CONTENT:
            return False
        self.phase = StreamPhase.COMMITTED
        self._visible = True
        return True

    def start_fallback(self) -> bool:
        if self.phase != StreamPhase.PRE_CONTENT or self.fallback_used:
            return False
        self.fallback_used = True
        return True

    def take_terminal(self) -> bool:
        if self.phase == StreamPhase.TERMINATED:
            return False
        self.phase = StreamPhase.TERMINATED
        return True

    @property
    def end_label(self) -> str:
        if self.phase != StreamPhase.TERMINATED:
            return "cancel"
        return "visible" if self._visible else "empty"
