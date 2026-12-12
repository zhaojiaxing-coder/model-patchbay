package com.modelpatchbay.business.infrastructure.session.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.modelpatchbay.business.domain.session.MessageEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface MessageMapper extends BaseMapper<MessageEntity> {
}
