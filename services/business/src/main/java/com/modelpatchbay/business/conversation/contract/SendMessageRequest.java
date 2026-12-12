package com.modelpatchbay.business.conversation.contract;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class SendMessageRequest {

    @NotNull
    private Integer turnId;

    @NotBlank
    @Size(max = 4000)
    private String content;

    @Size(max = 128)
    private String idempotencyKey;
}
