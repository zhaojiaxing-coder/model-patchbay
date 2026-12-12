package com.modelpatchbay.business.infrastructure.handoff.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.modelpatchbay.business.domain.handoff.HandoffEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface HandoffMapper extends BaseMapper<HandoffEntity> {
}
