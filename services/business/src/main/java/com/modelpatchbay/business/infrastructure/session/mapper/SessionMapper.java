package com.modelpatchbay.business.infrastructure.session.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.modelpatchbay.business.domain.session.SessionEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface SessionMapper extends BaseMapper<SessionEntity> {

    @Select("SELECT * FROM sessions WHERE id = #{id} FOR UPDATE")
    SessionEntity selectByIdForUpdate(@Param("id") String id);
}
