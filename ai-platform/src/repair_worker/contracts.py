from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, model_validator


class Contract(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


Reference = Literal["baseline", "failure", "source"]
HypothesisId = Literal["h1", "h2", "h3"]


class Hypothesis(Contract):
    id: HypothesisId
    cause: Literal["LOCATOR_CHANGED", "NO_LAYOUT_CHANGE", "OTHER"]
    evidence: list[Reference] = Field(max_length=3)
    counterEvidence: list[Reference] = Field(max_length=3)

    @model_validator(mode="after")
    def unique_refs(self):
        if any(len(set(refs)) != len(refs) for refs in (self.evidence, self.counterEvidence)):
            raise ValueError("Duplicate evidence reference")
        return self

    def grounded(self):
        return self.cause == "LOCATOR_CHANGED" and set(self.evidence) == {"baseline", "failure", "source"}


class Assessment(Contract):
    status: Literal["REPAIRABLE", "NOT_REPAIRABLE", "INSUFFICIENT_EVIDENCE"]
    reason: Literal["REVIEWED_LOCATOR_CHANGE", "NO_LAYOUT_CHANGE", "AMBIGUOUS", "MISSING_EVIDENCE"]
    hypotheses: list[Hypothesis] = Field(max_length=3)

    @model_validator(mode="after")
    def grounded_assessment(self):
        if len({h.id for h in self.hypotheses}) != len(self.hypotheses):
            raise ValueError("Duplicate hypothesis")
        if (self.status == "REPAIRABLE") != (self.reason == "REVIEWED_LOCATOR_CHANGE"):
            raise ValueError("Inconsistent assessment")
        if self.status == "REPAIRABLE" and not any(h.grounded() for h in self.hypotheses):
            raise ValueError("Repair hypothesis lacks evidence")
        return self


class Suggestion(Contract):
    status: Literal["EDIT", "ABSTAIN"]
    hypothesisId: HypothesisId | None
    siteId: Literal["site"] | None
    replacementId: Literal["replacement"] | None

    def verify(self, assessment):
        if self.status == "EDIT":
            if (self.siteId, self.replacementId) != ("site", "replacement") or not any(
                h.id == self.hypothesisId and h.grounded() for h in assessment.hypotheses
            ):
                raise ValueError("Edit is outside grounded scope")
        elif any((self.hypothesisId, self.siteId, self.replacementId)):
            raise ValueError("Abstention cannot carry a change")
