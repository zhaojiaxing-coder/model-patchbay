package com.modelpatchbay.business.conversation.contract;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class HandoffRequest {

    @NotNull
    private Integer turnId;

    @Size(max = 128)
    private String idempotencyKey;

    @Size(max = 255)
    private String reason;
}
