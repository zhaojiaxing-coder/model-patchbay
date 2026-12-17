package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.model.HandoffDefaults;
import com.modelpatchbay.business.shared.RequestHash;

import lombok.Value;

/** Legacy digests overlap across operations, so matching them also needs the stored message. */
@Value
class TurnIdentity {
    String hash;
    String legacyHash;
    String content;
    boolean allowCorrection;

    static TurnIdentity message(int turn, String content) {
        String payload = turn + ":" + content;
        return new TurnIdentity(
                RequestHash.sha256("v2:message:" + payload),
                RequestHash.sha256(payload),
                content,
                true);
    }

    static TurnIdentity handoff(int turn, String reason) {
        String payload = turn + ":" + (reason == null ? "N" : "S" + reason);
        return new TurnIdentity(
                RequestHash.sha256("v2:handoff:" + payload),
                RequestHash.sha256(turn + ":handoff:" + reason),
                HandoffDefaults.HANDOFF_MESSAGE,
                false);
    }
}
