package com.modelpatchbay.business.domain.ticket;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.modelpatchbay.business.common.TableNames;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName(TableNames.TICKETS)
public class TicketEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String sessionId;
    private Integer sourceTurnId;
    private String status;
    private String operation;
    private String issueType;
    private String orderId;
    private String fieldsJson;
    private String missingFieldsJson;
    private BigDecimal riskScore;
    private String idempotencyKey;
    private String requestHash;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
