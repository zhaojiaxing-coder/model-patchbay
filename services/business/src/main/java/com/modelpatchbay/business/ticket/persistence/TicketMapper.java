package com.modelpatchbay.business.ticket.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.modelpatchbay.business.ticket.model.TicketEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface TicketMapper extends BaseMapper<TicketEntity> {

    @Select("SELECT * FROM tickets WHERE id = #{id} FOR UPDATE")
    TicketEntity findForUpdate(@Param("id") String id);
}
