package com.modelpatchbay.business.domain.ticket;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.modelpatchbay.business.common.TableNames;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName(TableNames.TICKET_EVENTS)
public class TicketEventEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String ticketId;
    private String eventType;
    private String actor;
    private String fromStatus;
    private String toStatus;
    private Integer sourceTurnId;
    private String payloadJson;
    private String idempotencyKey;
    private LocalDateTime createdAt;
}
