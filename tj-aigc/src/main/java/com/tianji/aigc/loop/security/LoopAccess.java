package com.tianji.aigc.loop.security;

import com.tianji.aigc.loop.config.LoopProperties;
import com.tianji.aigc.loop.domain.AgentRun;
import com.tianji.aigc.loop.exception.LoopException;
import com.tianji.api.client.user.UserClient;
import com.tianji.common.enums.UserType;
import com.tianji.common.utils.UserContext;
import lombok.RequiredArgsConstructor;

import java.util.Objects;

@RequiredArgsConstructor
public class LoopAccess {
    private final UserClient users;
    private final LoopProperties properties;

    public Long user() {
        Long id = UserContext.getUser();
        if (id == null) throw new LoopException(401, "请先登录");
        return id;
    }

    public void owner(AgentRun run) {
        if (!Objects.equals(user(), run.getUserId())) throw new LoopException(403, "无权访问该运行");
    }

    public Long reviewer() {
        Long id = user();
        var user = users.queryUserById(id);
        if (user == null || !Objects.equals(user.getId(), id) || !Objects.equals(user.getType(), UserType.STAFF.getValue())
                || user.getRoleId() == null || !properties.getReviewerRoleIds().contains(user.getRoleId()))
            throw new LoopException(403, "需要已配置的退款审核角色");
        return id;
    }

    public void readable(AgentRun run) {
        if (!Objects.equals(user(), run.getUserId())) reviewer();
    }
}
