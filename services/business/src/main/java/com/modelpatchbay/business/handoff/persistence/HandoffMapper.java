package com.modelpatchbay.business.handoff.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.modelpatchbay.business.handoff.model.HandoffEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface HandoffMapper extends BaseMapper<HandoffEntity> {
}
