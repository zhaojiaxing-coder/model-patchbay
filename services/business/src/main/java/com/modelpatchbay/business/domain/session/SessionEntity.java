package com.modelpatchbay.business.domain.session;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.modelpatchbay.business.common.TableNames;
import com.baomidou.mybatisplus.annotation.Version;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName(TableNames.SESSIONS)
public class SessionEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String status;
    private Integer currentTurnId;
    private Integer riskStreak;

    @Version
    private Long version;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
