package com.modelpatchbay.business.conversation.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;
import com.modelpatchbay.business.shared.TableNames;

import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName(TableNames.SESSIONS)
public class SessionEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String status;
    private Integer currentTurnId;
    private Integer riskStreak;

    @Version private Long version;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public enum SessionStatus {
        ACTIVE,
        WAITING_USER,
        WAITING_CONFIRM,
        WAITING_HUMAN,
        CLOSED
    }
}
