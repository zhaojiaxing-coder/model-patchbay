from __future__ import annotations

from enum import StrEnum

from pydantic import BaseModel, Field


class Action(StrEnum):
    AI_RESOLVED = "AI_RESOLVED"
    AI_CLARIFIED_RESOLVED = "AI_CLARIFIED_RESOLVED"
    AI_ESCALATED_RESOLVED = "AI_ESCALATED_RESOLVED"
    CLARIFY = "CLARIFY"
    DRAFT_TICKET = "DRAFT_TICKET"
    HANDOFF = "HANDOFF"
    REFUSED = "REFUSED"
    UNRESOLVED = "UNRESOLVED"


class Role(StrEnum):
    USER = "user"
    ASSISTANT = "assistant"


class Turn(BaseModel):
    turn_id: int
    role: Role
    text: str
    expected_action: Action | None = None
    required_fields: list[str] = Field(default_factory=list)
    answer_points: list[str] = Field(default_factory=list)
    evidence_ids: list[str] = Field(default_factory=list)


class TicketFields(BaseModel):
    order_id: str | None = None
    issue_type: str | None = None
    priority: str | None = None
    contact: str | None = None
    summary: str | None = None


class Conversation(BaseModel):
    conversation_id: str
    turns: list[Turn]
    final_label: Action
    ticket_fields: TicketFields = Field(default_factory=TicketFields)
    source: str
    source_url: str | None = None
    source_version: str | None = None
    license: str
    language: str
    scenario: str
    difficulty: str
    template_family: str
    source_type: str  # real_public | crowd_task | faq_rewrite | synthetic_gap
    label_source: str = "manual_seed"  # dialog_act | manual_seed | human_annotation
    pii_status: str = "checked"
    split: str  # dev | holdout

    @property
    def user_turns(self) -> list[Turn]:
        return [turn for turn in self.turns if turn.role == Role.USER]
