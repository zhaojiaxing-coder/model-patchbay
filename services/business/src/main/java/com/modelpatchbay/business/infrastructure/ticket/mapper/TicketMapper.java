package com.modelpatchbay.business.infrastructure.ticket.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.modelpatchbay.business.domain.ticket.TicketEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface TicketMapper extends BaseMapper<TicketEntity> {

    @Select("SELECT * FROM tickets WHERE id = #{id} FOR UPDATE")
    TicketEntity findForUpdate(@Param("id") String id);
}
