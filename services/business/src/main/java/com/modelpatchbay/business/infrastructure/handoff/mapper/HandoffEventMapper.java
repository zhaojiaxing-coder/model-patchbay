package com.modelpatchbay.business.infrastructure.handoff.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.modelpatchbay.business.domain.handoff.HandoffEventEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface HandoffEventMapper extends BaseMapper<HandoffEventEntity> {
}
