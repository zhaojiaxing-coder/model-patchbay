package com.modelpatchbay.business.handoff.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.modelpatchbay.business.shared.TableNames;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName(TableNames.HANDOFF_EVENTS)
public class HandoffEventEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String handoffId;
    private String eventType;
    private String actor;
    private String fromState;
    private String toState;
    private LocalDateTime createdAt;
}
