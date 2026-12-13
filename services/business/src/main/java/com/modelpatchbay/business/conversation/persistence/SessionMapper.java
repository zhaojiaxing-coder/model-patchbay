package com.modelpatchbay.business.conversation.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.modelpatchbay.business.conversation.model.SessionEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface SessionMapper extends BaseMapper<SessionEntity> {

    @Insert("""
            INSERT INTO sessions(id, status, created_at, updated_at, creation_key, creation_input_hash)
            VALUES (#{id}, 'ACTIVE', now(), now(), #{key}, #{hash})
            ON CONFLICT (creation_key) DO NOTHING
            """)
    int insertOnce(@Param("id") String id, @Param("key") String key, @Param("hash") String hash);

    @Select("SELECT * FROM sessions WHERE creation_key = #{key} AND creation_input_hash = #{hash}")
    SessionEntity findCreation(@Param("key") String key, @Param("hash") String hash);

    @Select("SELECT * FROM sessions WHERE id = #{id} FOR UPDATE")
    SessionEntity selectByIdForUpdate(@Param("id") String id);
}
