package com.tianji.aigc.loop.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianji.aigc.config.AIProperties;
import com.tianji.aigc.config.SystemPromptConfig;
import com.tianji.aigc.loop.config.LoopProperties;
import com.tianji.aigc.loop.domain.AgentRun;
import com.tianji.aigc.loop.dto.StartRefundRunCommand;
import com.tianji.aigc.loop.enums.AgentStatus;
import com.tianji.aigc.loop.exception.LoopException;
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
import com.tianji.aigc.loop.support.LoopMessages;
import com.tianji.aigc.loop.tool.RefundTools;
import com.tianji.aigc.loop.tool.ToolExecutePolicy;
import com.tianji.aigc.loop.tool.ToolExecutor;
import com.tianji.aigc.loop.tool.ToolRegistry;
import com.tianji.aigc.service.ChatSessionService;
import com.tianji.api.client.course.CourseClient;
import com.tianji.api.client.trade.TradeClient;
import com.tianji.api.client.user.UserClient;
import com.tianji.api.dto.course.CourseBaseInfoDTO;
import com.tianji.api.dto.trade.RefundContextDTO;
import com.tianji.api.dto.user.UserDTO;
import com.tianji.common.utils.UserContext;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

import static com.tianji.aigc.loop.domain.AgentRun.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 真实 JDBC 事务/快照/工具回调，模型与业务服务可控，不调用百炼或支付接口。 */
class AgentLoopIntegrationTest {
    JdbcTemplate jdbc;
    TransactionTemplate tx;
    ObjectMapper mapper;
    LoopJson json;
    LoopProperties properties;
    CheckpointStore store;
    CourseClient courses;
    TradeClient trade;
    UserClient users;
    ChatModel chatModel;
    RefundContextDTO context;
    RefundBusinessGateway business;
    ToolRegistry registry;
    ToolExecutePolicy policy;
    ToolExecutor executor;
    LoopModelGateway model;
    AgentLoopRunner runner;
    RunRecoveryService recovery;
    LoopAccess access;
    ApprovalService approvals;
    LoopFacade facade;

    @BeforeEach
    void setup() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=3000");
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        String ddl = new ClassPathResource("sql/agent_loop.sql").getContentAsString(StandardCharsets.UTF_8)
                .replaceAll("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin", "");
        for (String statement : ddl.split(";")) if (!statement.isBlank()) jdbc.execute(statement);
        jdbc.execute("CREATE TABLE chat_session(id BIGINT PRIMARY KEY, session_id VARCHAR(64), user_id BIGINT)");
        jdbc.update("INSERT INTO chat_session VALUES(1,'session',7)");
        mapper = new ObjectMapper().findAndRegisterModules();
        json = new LoopJson(mapper);
        properties = new LoopProperties();
        properties.setReviewerRoleIds(Set.of(99L));
        store = spy(new CheckpointStore(jdbc, tx, json, properties));
        courses = mock(CourseClient.class);
        trade = mock(TradeClient.class);
        users = mock(UserClient.class);
        chatModel = mock(ChatModel.class);
        when(chatModel.getDefaultOptions()).thenReturn(ToolCallingChatOptions.builder().model("test-model").build());
        context = new RefundContextDTO();
        context.setOrderDetailId(9001L);
        context.setOrderId(9000L);
        context.setUserId(7L);
        context.setCourseId(101L);
        context.setCourseName("Java入门");
        context.setPaidAmountFen(9900);
        context.setEligible(true);
        context.setBusinessVersion("business-v1");
        when(trade.getRefundContext(9001L)).thenAnswer(call -> {
            assertEquals(7L, UserContext.getUser(), "后台必须恢复原发起人");
            return json.read(json.write(context), RefundContextDTO.class);
        });
        var course = new CourseBaseInfoDTO();
        course.setId(101L);
        course.setName("Java入门");
        course.setPrice(19900);
        when(courses.baseInfo(101L, true)).thenReturn(course);
        var reviewer = new UserDTO();
        reviewer.setId(98L);
        reviewer.setType(1);
        reviewer.setRoleId(99L);
        when(users.queryUserById(98L)).thenReturn(reviewer);
        business = new RefundBusinessGateway(trade);
        registry = new ToolRegistry(new RefundTools(courses, business, store, json));
        policy = new ToolExecutePolicy(mapper, json);
        executor = spy(new ToolExecutor());
        model = new LoopModelGateway(chatModel, registry, json);
        runner = new AgentLoopRunner(store, properties, model, registry, policy, executor, business, json);
        recovery = mock(RunRecoveryService.class);
        access = new LoopAccess(users, properties);
        approvals = new ApprovalService(store, access, recovery);
        facade = new LoopFacade(store, properties, access, business, model, recovery, json,
                MessageWindowChatMemory.builder().build(), mock(ChatSessionService.class), new SystemPromptConfig(null, new AIProperties()));
        UserContext.setUser(7L);
    }

    @AfterEach void clear() { UserContext.removeUser(); }

    private ChatResponse response(String text, AssistantMessage.ToolCall... calls) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text, Map.of(), List.of(calls)))));
    }

    private AssistantMessage.ToolCall query() { return new AssistantMessage.ToolCall("model-query", "function", "queryCourseById", "{\"courseId\":101}"); }
    private AssistantMessage.ToolCall prepare() {
        return new AssistantMessage.ToolCall("model-refund", "function", "prepareRefund", "{\"orderDetailId\":9001,\"refundReason\":\"课程不适合\",\"questionDesc\":\"希望取消后续学习\"}");
    }
    private String start() { return facade.start(new StartRefundRunCommand("session", "request", 9001L, "请生成预退款草稿", true)).runId(); }
    private AgentRun paused() {
        when(chatModel.call(any(Prompt.class))).thenReturn(response("", query(), prepare()), response("已生成草稿"));
        String id = start();
        runner.resume(id);
        var run = store.get(id);
        assertEquals(AgentStatus.WAITING_APPROVAL, run.getStatus());
        return run;
    }
    private void approve(AgentRun run) {
        UserContext.setUser(98L);
        var a = run.getApprovals().get(run.getApprovals().size() - 1);
        approvals.decide(a.getId(), true, a.getVersion(), "同意生成草稿");
        UserContext.setUser(7L);
    }
    private long drafts() { return jdbc.queryForObject("SELECT COUNT(*) FROM refund_draft", Long.class); }

    @Test void pauseApproveAndRestoreUsingNewRunnerWithoutRepeatingQuery() {
        var paused = paused();
        assertEquals(0, drafts());
        assertEquals(1, paused.getNextToolIndex());
        assertEquals(1, paused.getModelCalls());
        verify(courses).baseInfo(101L, true);
        approve(paused);

        var restartedStore = new CheckpointStore(jdbc, tx, json, properties);
        var restartedRegistry = new ToolRegistry(new RefundTools(courses, business, restartedStore, json));
        var restarted = new AgentLoopRunner(restartedStore, properties, model, restartedRegistry, policy, executor, business, json);
        restarted.resume(paused.getId());
        var done = restartedStore.get(paused.getId());
        assertEquals(AgentStatus.SUCCEEDED, done.getStatus());
        assertEquals("DRAFT_CREATED", done.getResultType());
        assertEquals(1, drafts());
        verify(courses, times(1)).baseInfo(101L, true);
        assertEquals(2, done.getModelCalls());
        String result = done.getCalls().get(1).getResult();
        assertEquals(9900, mapperValue(result, "proposedRefundAmountFen"));
        verify(chatModel, times(2)).call(argThat((Prompt prompt) -> {
            var options = (ToolCallingChatOptions) prompt.getOptions();
            assertFalse(options.getInternalToolExecutionEnabled());
            assertEquals(2, options.getToolCallbacks().size());
            return true;
        }));
        var replies = LoopMessages.restore(done).stream().filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast).findFirst().orElseThrow().getResponses();
        assertEquals(List.of("model-query", "model-refund"), replies.stream().map(ToolResponseMessage.ToolResponse::id).toList());
        assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM agent_checkpoint", Long.class) > 5);
    }

    private int mapperValue(String value, String field) {
        try { return mapper.readTree(value).get(field).asInt(); } catch (Exception e) { throw new AssertionError(e); }
    }

    @Test void duplicateApprovalDoesNotInvalidateActiveWorkerOrCreateAnotherDraft() {
        var paused = paused();
        approve(paused);
        var claimed = store.claim(paused.getId(), "worker");
        UserContext.setUser(98L);
        var a = paused.getApprovals().get(0);
        approvals.decide(a.getId(), true, a.getVersion(), "重复点击");
        assertEquals(claimed.getLeaseToken(), store.get(claimed.getId()).getLeaseToken());
        assertEquals(claimed.getVersion(), store.get(claimed.getId()).getVersion());
        store.release(claimed);
        runner.resume(paused.getId());
        approvals.decide(a.getId(), true, a.getVersion(), "再次点击");
        runner.resume(paused.getId());
        assertEquals(1, drafts());
    }

    @Test void rejectionCannotBeBypassedByAnotherModelToolCall() {
        when(chatModel.call(any(Prompt.class))).thenReturn(response("", query(), prepare()), response("", prepare()), response("管理员拒绝"));
        String id = start();
        runner.resume(id);
        var run = store.get(id);
        UserContext.setUser(98L);
        approvals.decide(run.getApprovals().get(0).getId(), false, 1, "暂不批准");
        runner.resume(id);
        var result = store.get(id);
        assertEquals(AgentStatus.SUCCEEDED, result.getStatus());
        assertEquals("APPROVAL_REJECTED", result.getResultType());
        assertEquals(1, result.getApprovals().size());
        assertEquals(0, drafts());
        verify(executor, never()).execute(any(), argThat(c -> c.getName().equals("prepareRefund")), any());
    }

    @Test void changedBusinessBasisRequiresNewApprovalWithoutNewModelDecision() {
        var run = paused();
        approve(run);
        context.setPaidAmountFen(8800);
        context.setBusinessVersion("business-v2");
        runner.resume(run.getId());
        var again = store.get(run.getId());
        assertEquals(AgentStatus.WAITING_APPROVAL, again.getStatus());
        assertEquals(ApprovalStatus.INVALIDATED, again.getApprovals().get(0).getStatus());
        assertEquals(2, again.getApprovals().size());
        assertEquals(0, drafts());
        verify(chatModel, times(1)).call(any(Prompt.class));
        approve(again);
        runner.resume(run.getId());
        assertEquals(8800, mapperValue(store.get(run.getId()).getCalls().get(1).getResult(), "proposedRefundAmountFen"));
    }

    static class ProcessExit extends Error { }

    @Test void recoverDraftCommittedBeforeProcessExitWithoutExecutingToolAgain() {
        var run = paused();
        approve(run);
        var exitOnce = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(invocation -> {
            AgentRun saving = invocation.getArgument(0);
            if (saving.getDraftId() != null && exitOnce.compareAndSet(false, true)) throw new ProcessExit();
            return invocation.callRealMethod();
        }).when(store).commit(any());
        assertThrows(ProcessExit.class, () -> runner.resume(run.getId()));
        assertEquals(1, drafts());
        assertEquals(ToolStatus.EXECUTING, store.get(run.getId()).getCalls().get(1).getStatus());
        runner.resume(run.getId());
        assertEquals(AgentStatus.SUCCEEDED, store.get(run.getId()).getStatus());
        verify(executor, times(1)).execute(any(), argThat(c -> c.getName().equals("prepareRefund")), any());
        assertEquals(1, drafts());
    }

    @Test void cancellationAndLeaseFencingPreventLateWrites() {
        when(chatModel.call(any(Prompt.class))).thenReturn(response("hello"));
        String id = start();
        var old = store.claim(id, "old");
        jdbc.update("UPDATE agent_run SET lease_until=0 WHERE id=?", id);
        var next = store.claim(id, "next");
        assertNotNull(next);
        assertThrows(LoopException.class, () -> store.commit(old));
        facade.cancel(id);
        assertThrows(LoopException.class, () -> store.commit(next));
        assertEquals(AgentStatus.CANCELLED, store.get(id).getStatus());
        runner.resume(id);
        verify(chatModel, never()).call(any(Prompt.class));
    }

    @Test void concurrentClaimsHaveOnlyOneWinner() throws Exception {
        String id = start();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var barrier = new CyclicBarrier(2);
            Callable<AgentRun> task = () -> { barrier.await(); return store.claim(id, UUID.randomUUID().toString()); };
            var a = pool.submit(task);
            var b = pool.submit(task);
            assertEquals(1, (a.get(5, TimeUnit.SECONDS) == null ? 0 : 1) + (b.get(5, TimeUnit.SECONDS) == null ? 0 : 1));
        } finally { pool.shutdownNow(); }
    }

    @Test void requestDeduplicationAndActiveConversationConstraint() {
        String id = start();
        assertEquals(id, start());
        assertThrows(LoopException.class, () -> facade.start(new StartRefundRunCommand("session", "request", 9001L, "不同请求", true)));
        assertThrows(LoopException.class, () -> facade.start(new StartRefundRunCommand("session", "another", 9001L, "另一次退款", true)));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_run", Long.class));
    }

    @Test void missingOrderWaitsForOwnerInputAndRetainsSameRun() {
        var initial = facade.start(new StartRefundRunCommand("session", "request", null, "我要退款", true));
        assertEquals(AgentStatus.WAITING_INPUT, initial.status());
        verify(chatModel, never()).call(any(Prompt.class));
        when(chatModel.call(any(Prompt.class))).thenReturn(response("", query(), prepare()));
        var continued = facade.input(initial.runId(), initial.version(), 9001L, "课程不合适，希望取消学习");
        runner.resume(continued.runId());
        assertEquals(AgentStatus.WAITING_APPROVAL, store.get(initial.runId()).getStatus());
        assertEquals(2, store.get(initial.runId()).getUserInputs().size());
    }

    @Test void reviewerRoleAndOwnerIsolationAreEnforced() {
        var run = paused();
        assertThrows(LoopException.class, () -> approvals.get(run.getApprovals().get(0).getId()));
        UserContext.setUser(8L);
        assertThrows(LoopException.class, () -> facade.get(run.getId()));
        assertThrows(LoopException.class, () -> facade.cancel(run.getId()));
        UserContext.setUser(98L);
        assertNotNull(approvals.get(run.getApprovals().get(0).getId()));
        properties.setReviewerRoleIds(Set.of());
        assertThrows(LoopException.class, () -> approvals.pending(10));
    }

    @Test void approvalExpiresAndCannotResume() {
        var run = paused();
        store.mutate(run.getId(), latest -> {
            latest.setWaitingUntil(1);
            latest.getApprovals().get(0).setExpiresAt(1);
        });
        new RunRecoveryService(store, runner, mock(LoopWorkerPool.class)).scan();
        assertEquals(AgentStatus.EXPIRED, store.get(run.getId()).getStatus());
        assertEquals(ApprovalStatus.EXPIRED, store.get(run.getId()).getApprovals().get(0).getStatus());
        UserContext.setUser(98L);
        assertThrows(LoopException.class, () -> approvals.decide(run.getApprovals().get(0).getId(), true, 1, "过期批准"));
        assertEquals(0, drafts());
    }

    @Test void forgedUnknownAndMismatchedToolsNeverExecute() {
        when(chatModel.call(any(Prompt.class))).thenReturn(response("", new AssistantMessage.ToolCall("x", "function", "applyRefund", "{}"),
                new AssistantMessage.ToolCall("y", "function", "queryCourseById", "{\"courseId\":999}")), response("请补充"));
        String id = start();
        runner.resume(id);
        verifyNoInteractions(courses);
        verify(executor, never()).execute(any(), any(), any());
        assertEquals(0, drafts());
        assertTrue(store.get(id).getCalls().stream().allMatch(c -> c.getStatus() == ToolStatus.DENIED));
    }

    @Test void exhaustedBudgetNeverExecutesToolsAndModelConfigurationChangeFailsClearly() {
        properties.setMaxModelCalls(0);
        String id = start();
        runner.resume(id);
        assertEquals(AgentStatus.EXPIRED, store.get(id).getStatus());
        assertEquals("LIMIT_REACHED", store.get(id).getResultType());
        verify(chatModel, never()).call(any(Prompt.class));
    }

    @Test void changedModelConfigurationDoesNotSilentlyResumeOldRun() {
        String id = start();
        when(chatModel.getDefaultOptions()).thenReturn(ToolCallingChatOptions.builder().model("different-model").build());
        runner.resume(id);
        assertEquals(AgentStatus.FAILED, store.get(id).getStatus());
        verify(chatModel, never()).call(any(Prompt.class));
    }

    @Test void uncertainDraftCanBeExplicitlyRecoveredUsingOriginalOperation() {
        var run = paused();
        approve(run);
        doThrow(new IllegalStateException("模拟结果不明确")).when(executor).execute(any(), argThat(c -> c.getName().equals("prepareRefund")), any());
        runner.resume(run.getId());
        var uncertain = store.get(run.getId());
        assertEquals(AgentStatus.RECOVERY_REQUIRED, uncertain.getStatus());
        String operation = uncertain.getCalls().get(1).getOperationId();
        UserContext.setUser(98L);
        facade.recover(run.getId(), uncertain.getVersion());
        doCallRealMethod().when(executor).execute(any(), argThat(c -> c.getName().equals("prepareRefund")), any());
        runner.resume(run.getId());
        assertEquals(AgentStatus.SUCCEEDED, store.get(run.getId()).getStatus());
        assertEquals(operation, store.get(run.getId()).getDraftId());
        assertEquals(1, drafts());
        verify(courses, times(1)).baseInfo(101L, true);
    }

    @Test void concurrentOppositeReviewDecisionsHaveOneWinner() throws Exception {
        var run = paused();
        String id = run.getApprovals().get(0).getId();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var barrier = new CyclicBarrier(2);
            Callable<Boolean> approve = () -> {
                UserContext.setUser(98L);
                try { barrier.await(); approvals.decide(id, true, 1, "批准"); return true; }
                catch (LoopException conflict) { assertEquals(409, conflict.getStatus()); return false; }
                finally { UserContext.removeUser(); }
            };
            Callable<Boolean> reject = () -> {
                UserContext.setUser(98L);
                try { barrier.await(); approvals.decide(id, false, 1, "拒绝"); return true; }
                catch (LoopException conflict) { assertEquals(409, conflict.getStatus()); return false; }
                finally { UserContext.removeUser(); }
            };
            var a = pool.submit(approve);
            var b = pool.submit(reject);
            assertEquals(1, (a.get(5, TimeUnit.SECONDS) ? 1 : 0) + (b.get(5, TimeUnit.SECONDS) ? 1 : 0));
        } finally { pool.shutdownNow(); }
        assertEquals(0, drafts());
    }

    @Test void cancelledApprovalCannotBeUsedAndStaleWorkerCannotCreateDraft() {
        var paused = paused();
        String approval = paused.getApprovals().get(0).getId();
        facade.cancel(paused.getId());
        UserContext.setUser(98L);
        assertThrows(LoopException.class, () -> approvals.decide(approval, true, 1, "迟到的审核"));
        assertEquals(ApprovalStatus.INVALIDATED, store.get(paused.getId()).getApprovals().get(0).getStatus());
        assertEquals(0, drafts());
    }

    @Test void failedCheckpointRollsBackApprovalAndRunStateTogether() {
        var run = paused();
        UserContext.setUser(98L);
        jdbc.execute("ALTER TABLE agent_checkpoint RENAME TO checkpoint_backup");
        try {
            assertThrows(org.springframework.dao.DataAccessException.class,
                    () -> approvals.decide(run.getApprovals().get(0).getId(), true, 1, "提交时发生故障"));
            var unchanged = store.get(run.getId());
            assertEquals(AgentStatus.WAITING_APPROVAL, unchanged.getStatus());
            assertEquals(ApprovalStatus.PENDING, unchanged.getApprovals().get(0).getStatus());
            assertEquals(run.getVersion(), unchanged.getVersion());
        } finally { jdbc.execute("ALTER TABLE checkpoint_backup RENAME TO agent_checkpoint"); }
    }

    @Test void httpEndpointsReturnApprovalVersionAndStructuredDraft() throws Exception {
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new com.tianji.aigc.controller.AgentLoopController(facade, approvals)).build();
        when(chatModel.call(any(Prompt.class))).thenReturn(response("", query(), prepare()), response("草稿已生成"));
        var created = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/agent-runs/refund")
                        .contentType("application/json").content("{\"sessionId\":\"session\",\"clientRequestId\":\"request\",\"orderDetailId\":9001,\"question\":\"请生成预退款草稿\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn();
        String id = mapper.readTree(created.getResponse().getContentAsString()).get("runId").asText();
        runner.resume(id);
        String approval = store.get(id).getApprovals().get(0).getId();
        UserContext.setUser(98L);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent-approvals/" + approval))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.version").value(1));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/agent-approvals/" + approval + "/decision")
                        .contentType("application/json").content("{\"decision\":\"APPROVE\",\"expectedVersion\":1,\"comment\":\"同意\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        runner.resume(id);
        UserContext.setUser(7L);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent-runs/" + id))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.draft.proposedRefundAmountFen").value(9900));
    }

    @Test void cancellationKeepsDraftAlreadyWrittenBeforeCheckpoint() {
        var paused = paused();
        approve(paused);
        var claimed = store.claim(paused.getId(), "worker");
        var call = claimed.getCalls().get(1);
        String draft = json.write(Map.of("draftId", call.getOperationId(), "status", "DRAFT", "proposedRefundAmountFen", 9900));
        store.createDraft(claimed, call, draft);
        var cancelled = facade.cancel(paused.getId());
        assertEquals(AgentStatus.CANCELLED, cancelled.status());
        assertEquals(call.getOperationId(), cancelled.draftId());
        assertEquals(9900, cancelled.draft().get("proposedRefundAmountFen"));
        assertThrows(LoopException.class, () -> store.commit(claimed));
        assertEquals(1, drafts());
    }
}
