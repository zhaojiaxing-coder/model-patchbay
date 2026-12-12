package com.modelpatchbay.business.domain.handoff;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.modelpatchbay.business.common.TableNames;
import java.time.LocalDateTime;
import lombok.Data;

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
}
