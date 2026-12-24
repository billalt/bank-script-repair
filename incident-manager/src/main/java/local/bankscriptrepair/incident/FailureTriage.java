package local.bankscriptrepair.incident;

import local.bankscriptrepair.hintsdk.FailureContext;

/** A bounded projection of trusted diagnostics and the persisted diagnosis. */
record FailureTriage(String classification, boolean repairEligible, Reason reason, String action) {
    enum Reason {
        VERIFIED_LAYOUT, AUTHENTICATION, INFRASTRUCTURE, NETWORK, UNCLASSIFIED,
        DIAGNOSIS_PENDING, EVIDENCE_INSUFFICIENT, EVIDENCE_CONFLICT, AMBIGUOUS_LAYOUT, UNSUPPORTED_OPERATION,
        NO_LAYOUT_CHANGE, WORKFLOW_EVIDENCE_BLOCKED, INVESTIGATION_ABSTAINED
    }

    static FailureTriage assess(FailureContext context, String state, String finding, String preparation) {
        String classification = context == null ? "UNKNOWN" : context.category().name();
        switch (classification) {
            case "AUTHENTICATION": return blocked(classification, Reason.AUTHENTICATION, "Check the bank authentication configuration");
            case "INFRASTRUCTURE": return blocked(classification, Reason.INFRASTRUCTURE, "Check browser and worker health");
            case "NETWORK": return blocked(classification, Reason.NETWORK, "Check connectivity before retrying");
            default: break;
        }
        if (!"COMPLETED".equals(state))
            return blocked(classification, Reason.DIAGNOSIS_PENDING, "Wait for verified diagnosis evidence");
        if ("EVIDENCE_CORRUPT".equals(finding) || "POLICY_MISMATCH".equals(preparation)
                || "SOURCE_UNVERIFIED".equals(preparation))
            return blocked(classification, Reason.EVIDENCE_CONFLICT, "Reconcile the capture, source and release evidence");
        if (finding == null || finding.startsWith("EVIDENCE_") || "NO_BASELINE".equals(finding)
                || "ATTEMPTS_EXHAUSTED".equals(finding))
            return blocked(classification, Reason.EVIDENCE_INSUFFICIENT, "Collect the failure capture and a verified successful baseline");
        if (!"LAYOUT_CANDIDATE".equals(classification))
            return blocked(classification, Reason.UNCLASSIFIED, "Inspect the bounded runtime diagnostics");
        switch (context.operation()) {
            case LOGIN, GET_ACCOUNTS, GET_TRANSACTIONS -> { }
            default -> {
                return blocked(classification, Reason.UNSUPPORTED_OPERATION, "Review the operation and its validation profile");
            }
        }
        return switch (finding) {
            case "NORMALIZATION_UNKNOWN" -> blocked(classification, Reason.AMBIGUOUS_LAYOUT, "Review the layout and capture a comparable baseline");
            case "STRUCTURE_UNCHANGED", "DATA_VARIATION_ONLY" ->
                    blocked(classification, Reason.NO_LAYOUT_CHANGE, "Verify that the failure reproduces with a changed structure");
            case "STRUCTURE_CHANGED" -> "READY".equals(preparation)
                    ? new FailureTriage("VERIFIED_LAYOUT_MISMATCH", true, Reason.VERIFIED_LAYOUT, "Continue with evidence-backed investigation")
                    : blocked(classification, Reason.EVIDENCE_INSUFFICIENT, "Verify the release source and captures");
            default -> blocked(classification, Reason.EVIDENCE_INSUFFICIENT, "Collect and verify diagnosis evidence");
        };
    }

    FailureTriage workflow(String investigationState, String investigationReason) {
        if (!repairEligible) return this;
        if ("ABSTAINED".equals(investigationState))
            return blocked(classification, Reason.INVESTIGATION_ABSTAINED, "Review the investigation findings before proceeding");
        if ("INVESTIGATION_EVIDENCE_MISSING".equals(investigationReason) || "CODING_EVIDENCE_MISSING".equals(investigationReason))
            return blocked(classification, Reason.WORKFLOW_EVIDENCE_BLOCKED, "Collect the missing or ambiguous repair evidence");
        return this;
    }

    static String provider(String diagnostic, Integer status) {
        if (diagnostic == null) return null;
        return switch (diagnostic) {
            case "PROVIDER_CONNECTION" -> status == null ? "NETWORK" : "UNKNOWN";
            case "PROVIDER_TIMEOUT" -> status != null && status == 408 ? "TEMPORARY_PROVIDER" : "UNKNOWN";
            case "PROVIDER_RATE_LIMIT" -> status != null && status == 429 ? "TEMPORARY_PROVIDER" : "UNKNOWN";
            case "PROVIDER_UNAVAILABLE" -> status != null && status >= 500 && status <= 599 ? "TEMPORARY_PROVIDER" : "UNKNOWN";
            default -> null;
        };
    }

    private static FailureTriage blocked(String classification, Reason reason, String action) {
        return new FailureTriage(classification, false, reason, action);
    }
}
