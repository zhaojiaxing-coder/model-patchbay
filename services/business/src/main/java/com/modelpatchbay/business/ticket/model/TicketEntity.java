package com.modelpatchbay.business.ticket.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.modelpatchbay.business.shared.TableNames;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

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

    public enum TicketStatus {
        DRAFT,
        CONFIRMED,
        CANCELLED
    }

    public enum TicketOperation {
        TICKET("ticket");

        private final String value;

        TicketOperation(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }
    }
}
