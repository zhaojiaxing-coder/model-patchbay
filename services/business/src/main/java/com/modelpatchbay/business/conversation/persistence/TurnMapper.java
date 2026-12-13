package com.modelpatchbay.business.conversation.persistence;

import com.modelpatchbay.business.conversation.model.TurnEntity;
import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface TurnMapper {

    @Select("SELECT * FROM turns WHERE session_id = #{sessionId} AND status = 'COMPLETED' AND response_json IS NOT NULL")
    List<TurnEntity> completedForSession(@Param("sessionId") String sessionId);

    @Select("SELECT * FROM turns WHERE session_id = #{sessionId} AND turn_id = #{turnId}")
    TurnEntity find(
            @Param("sessionId") String sessionId,
            @Param("turnId") Integer turnId
    );

    @Select("SELECT * FROM turns WHERE session_id = #{sessionId} AND idempotency_key = #{key}")
    TurnEntity findByIdempotencyKey(
            @Param("sessionId") String sessionId,
            @Param("key") String key
    );

    @Insert("""
            INSERT INTO turns(
                session_id, turn_id, idempotency_key, request_hash, claim_token, status,
                business_trace_id, gateway_request_id, response_json, created_at, updated_at
            ) VALUES (
                #{sessionId}, #{turnId}, #{idempotencyKey}, #{requestHash}, #{claimToken}, #{status},
                #{businessTraceId}, #{gatewayRequestId}, #{responseJson}, #{createdAt}, #{updatedAt}
            )
            ON CONFLICT DO NOTHING
            """)
    int insert(TurnEntity turn);

    @Update("""
            UPDATE turns
            SET status = 'COMPLETED',
                gateway_request_id = #{gatewayRequestId},
                response_json = #{responseJson},
                updated_at = #{updatedAt}
            WHERE session_id = #{sessionId}
              AND turn_id = #{turnId}
              AND claim_token = #{claimToken}
              AND status = 'PROCESSING'
            """)
    int complete(TurnEntity turn);

    @Update("""
            UPDATE turns
            SET status = 'PROCESSING', claim_token = #{newToken}, updated_at = #{now}
            WHERE session_id = #{sessionId}
              AND turn_id = #{turnId}
              AND claim_token = #{oldToken}
              AND status = 'PROCESSING'
              AND updated_at < #{staleBefore}
            """)
    int takeoverStale(
            @Param("sessionId") String sessionId,
            @Param("turnId") Integer turnId,
            @Param("oldToken") String oldToken,
            @Param("newToken") String newToken,
            @Param("now") LocalDateTime now,
            @Param("staleBefore") LocalDateTime staleBefore
    );

    @Update("""
            UPDATE turns
            SET status = 'PROCESSING', claim_token = #{newToken}, updated_at = #{now},
                request_hash = #{requestHash}, idempotency_key = #{key},
                failure_code = NULL, gateway_request_id = NULL
            WHERE session_id = #{sessionId}
              AND turn_id = #{turnId}
              AND claim_token = #{oldToken}
              AND status = 'FAILED'
            """)
    int reclaimFailed(
            @Param("sessionId") String sessionId,
            @Param("turnId") Integer turnId,
            @Param("oldToken") String oldToken,
            @Param("newToken") String newToken,
            @Param("requestHash") String requestHash,
            @Param("key") String key,
            @Param("now") LocalDateTime now
    );

    @Update("""
            UPDATE turns
            SET status = 'FAILED', updated_at = #{now},
                failure_code = #{failureCode}, gateway_request_id = #{requestId}
            WHERE session_id = #{sessionId}
              AND turn_id = #{turnId}
              AND claim_token = #{claimToken}
              AND status = 'PROCESSING'
            """)
    int fail(
            @Param("sessionId") String sessionId,
            @Param("turnId") Integer turnId,
            @Param("claimToken") String claimToken,
            @Param("failureCode") String failureCode,
            @Param("requestId") String requestId,
            @Param("now") LocalDateTime now
    );
}
