package com.modelpatchbay.business.ticket.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.modelpatchbay.business.ticket.model.TicketEventEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface TicketEventMapper extends BaseMapper<TicketEventEntity> {
}
