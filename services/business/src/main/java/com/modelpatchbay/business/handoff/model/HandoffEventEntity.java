package com.modelpatchbay.business.handoff.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.modelpatchbay.business.shared.TableNames;

import lombok.Data;

import java.time.LocalDateTime;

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

    public enum HandoffEventType {
        REQUESTED,
        CONNECTED,
        ENDED
    }
}
