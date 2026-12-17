package com.modelpatchbay.business.handoff.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.modelpatchbay.business.shared.TableNames;

import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName(TableNames.HANDOFFS)
public class HandoffEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String sessionId;
    private Integer sourceTurnId;
    private String state;
    private String reason;
    private String idempotencyKey;
    private String requestHash;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public enum HandoffState {
        REQUESTED,
        CONNECTED,
        ENDED
    }
}
