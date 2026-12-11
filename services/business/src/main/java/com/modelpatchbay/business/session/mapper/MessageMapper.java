package com.modelpatchbay.business.session.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.modelpatchbay.business.session.MessageEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface MessageMapper extends BaseMapper<MessageEntity> {
}
