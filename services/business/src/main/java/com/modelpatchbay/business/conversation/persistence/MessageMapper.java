package com.modelpatchbay.business.conversation.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.modelpatchbay.business.conversation.model.MessageEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface MessageMapper extends BaseMapper<MessageEntity> {

    @Select("""
            SELECT content FROM messages
            WHERE session_id = #{sessionId} AND turn_id = #{turnId} AND role = 'user'
            """)
    String userContent(@Param("sessionId") String sessionId, @Param("turnId") Integer turnId);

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
