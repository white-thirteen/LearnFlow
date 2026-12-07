package com.tianji.promotion.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tianji.promotion.domain.po.MqInbox;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;

@Mapper
public interface MqInboxMapper extends BaseMapper<MqInbox> {

    @Insert("INSERT IGNORE INTO mq_inbox (event_id, create_time) VALUES (#{eventId}, #{createTime})")
    int insertIgnore(@Param("eventId") Long eventId, @Param("createTime") LocalDateTime createTime);
}
