CREATE TABLE IF NOT EXISTS `mq_inbox` (
    `event_id`    BIGINT   NOT NULL COMMENT '全局唯一事件ID',
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '消费时间',
    PRIMARY KEY (`event_id`),
    KEY `idx_create_time` (`create_time`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT ='优惠券MQ消费幂等记录表';
