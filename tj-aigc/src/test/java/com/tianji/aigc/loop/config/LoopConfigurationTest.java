package com.tianji.aigc.loop.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianji.aigc.config.AIProperties;
import com.tianji.aigc.config.SystemPromptConfig;
import com.tianji.aigc.enums.AgentTypeEnum;
import com.tianji.aigc.loop.runtime.AgentLoopRunner;
import com.tianji.aigc.loop.tool.ToolRegistry;
import com.tianji.aigc.service.ChatSessionService;
import com.tianji.api.client.course.CourseClient;
import com.tianji.api.client.trade.TradeClient;
import com.tianji.api.client.user.UserClient;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LoopConfigurationTest {
    @Test void disabledFeatureDoesNotCreateRuntimeOrRequireTables() {
        new ApplicationContextRunner().withUserConfiguration(LoopConfiguration.class)
                .withPropertyValues("tj.ai.loop.enabled=false").run(context -> {
                    assertNull(context.getStartupFailure());
                    assertFalse(context.containsBean("agentLoopRunner"));
                });
    }

    @Test void enabledConfigurationBindsReviewRolesAndCreatesRuntime() {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:config;MODE=MySQL");
        var model = mock(ChatModel.class);
        when(model.getDefaultOptions()).thenReturn(ToolCallingChatOptions.builder().model("test").build());
        // 扫描器使用替身，配置测试只检查真实 Bean 装配与属性绑定。
        new ApplicationContextRunner().withUserConfiguration(LoopConfiguration.class)
                .withPropertyValues("tj.ai.loop.enabled=true", "tj.ai.loop.reviewer-role-ids=99,100")
                .withBean(ObjectMapper.class, () -> new ObjectMapper().findAndRegisterModules())
                .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
                .withBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(source))
                .withBean(CourseClient.class, () -> mock(CourseClient.class))
                .withBean(TradeClient.class, () -> mock(TradeClient.class))
                .withBean(UserClient.class, () -> mock(UserClient.class))
                .withBean(ChatModel.class, () -> model)
                .withBean(ChatMemory.class, () -> MessageWindowChatMemory.builder().build())
                .withBean(ChatSessionService.class, () -> mock(ChatSessionService.class))
                .withBean(SystemPromptConfig.class, () -> {
                    var prompts = new AIProperties();
                    prompts.setSystem(new AIProperties.System());
                    return new SystemPromptConfig(null, prompts);
                })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertNotNull(context.getBean(AgentLoopRunner.class));
                    assertEquals(java.util.Set.of(99L, 100L), context.getBean(LoopProperties.class).getReviewerRoleIds());
                    assertEquals(2, context.getBean(ToolRegistry.class).callbacks(AgentTypeEnum.REFUND).length);
                    assertTrue(context.getBeansOfType(java.util.concurrent.Executor.class).isEmpty(), "Loop 线程池不能成为默认 @Async 执行器");
                });
    }
}
