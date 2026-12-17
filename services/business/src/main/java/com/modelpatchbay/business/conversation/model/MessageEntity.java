package com.modelpatchbay.business.conversation.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.modelpatchbay.business.shared.TableNames;

import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName(TableNames.MESSAGES)
public class MessageEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String sessionId;
    private Integer turnId;
    private String role;
    private String content;
    private String action;
    private String gatewayRequestId;
    private String businessTraceId;
    private LocalDateTime createdAt;

    public enum MessageRole {
        USER("user"),
        ASSISTANT("assistant"),
        SYSTEM("system");

        private final String value;

        MessageRole(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }
    }
}
