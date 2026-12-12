package com.modelpatchbay.business.infrastructure.session.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.modelpatchbay.business.domain.session.MessageEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface MessageMapper extends BaseMapper<MessageEntity> {

    @Update("""
            UPDATE messages SET content = #{content}
            WHERE session_id = #{sessionId} AND turn_id = #{turnId} AND role = 'user'
            """)
    int replaceUserContent(
            @Param("sessionId") String sessionId,
            @Param("turnId") Integer turnId,
            @Param("content") String content
    );
}
