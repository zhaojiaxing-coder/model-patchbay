package com.modelpatchbay.business.infrastructure.ticket.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.modelpatchbay.business.domain.ticket.TicketEventEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface TicketEventMapper extends BaseMapper<TicketEventEntity> {
}
