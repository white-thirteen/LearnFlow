package com.tianji.aigc.loop.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianji.aigc.config.SystemPromptConfig;
import com.tianji.aigc.loop.gateway.LoopModelGateway;
import com.tianji.aigc.loop.gateway.RefundBusinessGateway;
import com.tianji.aigc.loop.repository.CheckpointStore;
import com.tianji.aigc.loop.runtime.AgentLoopRunner;
import com.tianji.aigc.loop.runtime.LoopWorkerPool;
import com.tianji.aigc.loop.runtime.RunRecoveryService;
import com.tianji.aigc.loop.security.LoopAccess;
import com.tianji.aigc.loop.service.ApprovalService;
import com.tianji.aigc.loop.service.LoopFacade;
import com.tianji.aigc.loop.support.LoopJson;
import com.tianji.aigc.loop.tool.RefundTools;
import com.tianji.aigc.loop.tool.ToolExecutePolicy;
import com.tianji.aigc.loop.tool.ToolExecutor;
import com.tianji.aigc.loop.tool.ToolRegistry;
import com.tianji.aigc.service.ChatSessionService;
import com.tianji.api.client.course.CourseClient;
import com.tianji.api.client.trade.TradeClient;
import com.tianji.api.client.user.UserClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "tj.ai.loop", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(LoopProperties.class)
@EnableScheduling
public class LoopConfiguration {
    @Bean public LoopJson loopJson(ObjectMapper mapper) { return new LoopJson(mapper); }
    @Bean public CheckpointStore checkpointStore(JdbcTemplate jdbc, PlatformTransactionManager tx, LoopJson json, LoopProperties p) {
        if (p.getMaxModelCalls() < 1 || p.getMaxToolCalls() < 1 || p.getActiveBudgetMs() < 1 || p.getModelTimeoutMs() < 1
                || p.getToolTimeoutMs() < 1 || p.getApprovalTtlMs() < 1 || p.getInputTtlMs() < 1
                || p.getLeaseMs() < Math.max(p.getModelTimeoutMs(), p.getToolTimeoutMs()) * 2 + 10_000)
            throw new IllegalStateException("Agent Loop 预算无效，租约应大于最长步骤超时的两倍加10秒");
        return new CheckpointStore(jdbc, new TransactionTemplate(tx), json, p);
    }
    @Bean public RefundBusinessGateway refundBusinessGateway(TradeClient trade) { return new RefundBusinessGateway(trade); }
    @Bean public RefundTools refundTools(CourseClient courses, RefundBusinessGateway business, CheckpointStore store, LoopJson json) { return new RefundTools(courses, business, store, json); }
    @Bean public ToolRegistry loopToolRegistry(RefundTools tools) { return new ToolRegistry(tools); }
    @Bean public ToolExecutePolicy toolExecutePolicy(ObjectMapper mapper, LoopJson json) { return new ToolExecutePolicy(mapper, json); }
    @Bean public ToolExecutor loopToolExecutor() { return new ToolExecutor(); }
    @Bean public LoopModelGateway loopModelGateway(ChatModel model, ToolRegistry registry, LoopJson json) { return new LoopModelGateway(model, registry, json); }
    @Bean public AgentLoopRunner agentLoopRunner(CheckpointStore store, LoopProperties p, LoopModelGateway model, ToolRegistry registry, ToolExecutePolicy policy, ToolExecutor executor, RefundBusinessGateway business, LoopJson json) {
        return new AgentLoopRunner(store, p, model, registry, policy, executor, business, json);
    }
    @Bean(destroyMethod = "close") public LoopWorkerPool agentLoopWorkers() { return new LoopWorkerPool(); }
    @Bean public RunRecoveryService runRecoveryService(CheckpointStore store, AgentLoopRunner runner, LoopWorkerPool agentLoopWorkers) { return new RunRecoveryService(store, runner, agentLoopWorkers); }
    @Bean public LoopAccess loopAccess(UserClient users, LoopProperties p) { return new LoopAccess(users, p); }
    @Bean public ApprovalService approvalService(CheckpointStore store, LoopAccess access, RunRecoveryService recovery) { return new ApprovalService(store, access, recovery); }
    @Bean public LoopFacade loopFacade(CheckpointStore store, LoopProperties p, LoopAccess access, RefundBusinessGateway business, LoopModelGateway model, RunRecoveryService recovery, LoopJson json, ChatMemory memory, ChatSessionService sessions, SystemPromptConfig prompts) {
        return new LoopFacade(store, p, access, business, model, recovery, json, memory, sessions, prompts);
    }
}
