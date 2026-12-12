package com.modelpatchbay.business.conversation.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.modelpatchbay.business.conversation.model.SessionEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface SessionMapper extends BaseMapper<SessionEntity> {

    @Select("SELECT * FROM sessions WHERE id = #{id} FOR UPDATE")
    SessionEntity selectByIdForUpdate(@Param("id") String id);
}
