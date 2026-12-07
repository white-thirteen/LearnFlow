package com.tianji.aigc.loop.repository;

import com.tianji.aigc.loop.config.LoopProperties;
import com.tianji.aigc.loop.domain.AgentRun;
import com.tianji.aigc.loop.enums.AgentStatus;
import com.tianji.aigc.loop.exception.LoopException;
import com.tianji.aigc.loop.support.LoopJson;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import static com.tianji.aigc.loop.domain.AgentRun.*;

/** 所有运行变更与快照、工具记录和审核记录在同一短事务中提交。 */
@RequiredArgsConstructor
public class CheckpointStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final LoopJson json;
    private final LoopProperties properties;

    /** 恢复最新 AgentRun 数据；租约字段以运行表列值为准，因为 release 不重写快照 JSON。 */
    public AgentRun get(String id) { return load(id, false); }

    private AgentRun load(String id, boolean lock) {
        var rows = jdbc.query("SELECT snapshot_json, version, lease_token, lease_until, lease_owner FROM agent_run WHERE id=?"
                        + (lock ? " FOR UPDATE" : ""), (rs, n) -> {
            var run = json.read(rs.getString(1), AgentRun.class);
            run.setVersion(rs.getLong(2));
            run.setLeaseToken(rs.getLong(3));
            run.setLeaseUntil(rs.getLong(4));
            run.setLeaseOwner(rs.getString(5));
            return run;
        }, id);
        if (rows.isEmpty()) throw new LoopException(404, "Agent 运行不存在");
        return rows.get(0);
    }

    /**
     * 保存初始运行和首个 checkpoint，处理创建幂等及同会话唯一活动运行约束。
     * 相同用户、clientRequestId、请求摘要返回已有运行；复用请求ID但改变内容则拒绝。
     */
    public AgentRun create(AgentRun run) {
        return transactions.execute(tx -> {
            // 与删除会话和另一次创建串行，避免创建孤立运行。
            var sessions = jdbc.queryForList("SELECT id FROM chat_session WHERE session_id=? AND user_id=? FOR UPDATE",
                    run.getSessionId(), run.getUserId());
            if (sessions.isEmpty()) throw new LoopException(404, "会话不存在或无权访问");
            var existing = jdbc.queryForList("SELECT id FROM agent_run WHERE user_id=? AND client_request_id=?", String.class,
                    run.getUserId(), run.getClientRequestId());
            if (!existing.isEmpty()) {
                var previous = get(existing.get(0));
                if (!Objects.equals(previous.getRequestDigest(), run.getRequestDigest())) throw new LoopException(409, "同一请求标识不能用于不同内容");
                return previous;
            }
            if (active(run.getUserId(), run.getSessionId()) != null) throw new LoopException(409, "该会话已有未结束的退款任务");
            run.setVersion(1);
            run.setCreatedAt(System.currentTimeMillis());
            run.setUpdatedAt(run.getCreatedAt());
            jdbc.update("INSERT INTO agent_run(id,user_id,session_id,client_request_id,active_key,status,version,lease_token,lease_until,lease_owner,updated_at,snapshot_json) VALUES(?,?,?,?,?,?,?,0,0,NULL,?,?)",
                    run.getId(), run.getUserId(), run.getSessionId(), run.getClientRequestId(), activeKey(run),
                    run.getStatus().name(), run.getVersion(), run.getUpdatedAt(), json.write(run));
            saveChildren(run);
            return run;
        });
    }

    public String active(Long userId, String sessionId) {
        var ids = jdbc.queryForList("SELECT id FROM agent_run WHERE active_key=?", String.class, userId + ":" + sessionId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * 领取执行权，由 AgentLoopRunner.resume 首先调用。
     * 行锁串行化并发领取；仅 CREATED/RUNNING 且旧租约已过期的任务可以获得新租约。
     */
    public AgentRun claim(String id, String worker) {
        return transactions.execute(tx -> {
            var run = load(id, true);
            long now = System.currentTimeMillis();
            if (!(run.getStatus() == AgentStatus.CREATED || run.getStatus() == AgentStatus.RUNNING)
                    || run.getLeaseUntil() > now) return null;
            // token 每次领取递增，旧工作者即使稍后返回，也不能冒用新租约提交结果。
            run.setLeaseToken(run.getLeaseToken() + 1);
            run.setLeaseOwner(worker);
            run.setLeaseUntil(now + properties.getLeaseMs());
            run.setStatus(AgentStatus.RUNNING);
            persist(run);
            return run;
        });
    }

    /**
     * 运行器提交一个执行边界，同时续租；校验执行权和版本后交给 persist 原子保存。
     * 模型响应、执行意图、工具结果、审核暂停和任务结束均通过此方法提交。
     */
    public void commit(AgentRun run) {
        transactions.executeWithoutResult(tx -> {
            var current = load(run.getId(), true);
            requireLease(current, run);
            if (current.getVersion() != run.getVersion()) throw new LoopException(409, "运行状态已变化");
            run.setLeaseUntil(System.currentTimeMillis() + properties.getLeaseMs());
            persist(run);
        });
    }

    /**
     * 外部动作的修改入口：审核、补充输入、取消、显式恢复和等待过期处理。
     * 在行锁内加载最新状态并执行 change；实际发生变化时撤销旧租约，再保存新快照。
     */
    public AgentRun mutate(String id, Consumer<AgentRun> change) {
        return transactions.execute(tx -> {
            var run = load(id, true);
            String before = json.write(run);
            change.accept(run);
            // 相同审核决定等幂等请求没有数据变化，保留正在执行者的租约和版本。
            if (before.equals(json.write(run))) return run;
            // 外部输入/审核/取消使旧执行者失效。
            run.setLeaseToken(run.getLeaseToken() + 1);
            run.setLeaseUntil(0);
            run.setLeaseOwner(null);
            persist(run);
            return run;
        });
    }

    /** 退出本次后台执行时释放自己的租约；条件匹配确保不会误释放后来工作者的新租约。 */
    public void release(AgentRun run) {
        jdbc.update("UPDATE agent_run SET lease_until=0,lease_owner=NULL WHERE id=? AND lease_token=? AND lease_owner=?",
                run.getId(), run.getLeaseToken(), run.getLeaseOwner());
    }

    /** 为定时扫描找出可执行且无有效租约的任务，包含进程退出后遗留的 RUNNING 任务。 */
    public List<String> runnable() {
        return jdbc.queryForList("SELECT id FROM agent_run WHERE status IN ('CREATED','RUNNING') AND lease_until<=? ORDER BY updated_at LIMIT 20",
                String.class, System.currentTimeMillis());
    }

    public List<String> waiting() {
        return jdbc.queryForList("SELECT id FROM agent_run WHERE status IN ('WAITING_APPROVAL','WAITING_INPUT') ORDER BY updated_at LIMIT 100", String.class);
    }

    public List<String> approvalIds(int limit) {
        return jdbc.queryForList("SELECT id FROM agent_approval WHERE status='PENDING' ORDER BY expires_at LIMIT ?", String.class, limit);
    }

    public String approvalRun(String approvalId) {
        var ids = jdbc.queryForList("SELECT run_id FROM agent_approval WHERE id=?", String.class, approvalId);
        if (ids.isEmpty()) throw new LoopException(404, "审核单不存在");
        return ids.get(0);
    }

    /** 按业务幂等ID找回草稿，处理“草稿已成功写入，但工具结果还未保存”的中断窗口。 */
    public String draft(String operationId) {
        var rows = jdbc.queryForList("SELECT snapshot_json FROM refund_draft WHERE operation_id=?", String.class, operationId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<AgentRun> sessionRuns(Long userId, String sessionId) {
        var ids = jdbc.queryForList("SELECT id FROM agent_run WHERE user_id=? AND session_id=? ORDER BY updated_at DESC LIMIT 30", String.class,
                userId, sessionId);
        java.util.Collections.reverse(ids);
        return ids.stream().map(this::get).toList();
    }

    /**
     * 在本地事务内写入预退款草稿；调用方为 RefundTools.prepareRefund。
     * 先检查当前执行权，再按 operationId 复用已有结果；数据库唯一索引提供重复写入约束。
     * 草稿写入和随后运行器的 succeeded 提交分属两个事务，恢复时要用 draft 找回结果。
     */
    public String createDraft(AgentRun run, Call call, String value) {
        return transactions.execute(tx -> {
            var current = load(run.getId(), true);
            // 与取消操作锁住同一运行行，失效工作者不能在取消提交后继续创建草稿。
            requireLease(current, run);
            if (current.getVersion() != run.getVersion()) throw new LoopException(409, "运行已变化，停止创建草稿");
            String existing = draft(call.getOperationId());
            if (existing != null) return existing;
            jdbc.update("INSERT INTO refund_draft(id,operation_id,run_id,user_id,order_detail_id,snapshot_json,created_at) VALUES(?,?,?,?,?,?,?)",
                    call.getOperationId(), call.getOperationId(), run.getId(), run.getUserId(), run.getOrder().getOrderDetailId(), value, System.currentTimeMillis());
            return value;
        });
    }

    /** 校验状态、token、租约持有者和期限；调用方需在事务中持有运行行锁。 */
    private void requireLease(AgentRun current, AgentRun expected) {
        if (current.getStatus() != AgentStatus.RUNNING || current.getLeaseToken() != expected.getLeaseToken()
                || !Objects.equals(current.getLeaseOwner(), expected.getLeaseOwner()) || current.getLeaseUntil() <= System.currentTimeMillis())
            throw new LoopException(409, "运行已取消、暂停或执行租约失效");
    }

    /**
     * 在调用方事务中递增运行版本，更新最新快照，再同步保存 checkpoint、调用和审核记录。
     * WHERE version 提供版本冲突检查；任一子记录保存失败，整个数据库事务一起回滚。
     */
    private void persist(AgentRun run) {
        long previous = run.getVersion();
        run.setVersion(previous + 1);
        run.setUpdatedAt(System.currentTimeMillis());
        int changed = jdbc.update("UPDATE agent_run SET active_key=?,status=?,version=?,lease_token=?,lease_until=?,lease_owner=?,updated_at=?,snapshot_json=? WHERE id=? AND version=?",
                activeKey(run), run.getStatus().name(), run.getVersion(), run.getLeaseToken(), run.getLeaseUntil(), run.getLeaseOwner(), run.getUpdatedAt(), json.write(run), run.getId(), previous);
        if (changed != 1) throw new LoopException(409, "运行版本冲突");
        saveChildren(run);
    }

    /** 非终态占用“用户:会话”唯一键，终态置空后允许该会话创建下一次任务。 */
    private String activeKey(AgentRun run) {
        return run.getStatus().terminal() ? null : run.getUserId() + ":" + run.getSessionId();
    }

    /** checkpoint 按版本追加历史快照，工具执行表和审核表同步更新各自的最新状态。 */
    private void saveChildren(AgentRun run) {
        jdbc.update("INSERT INTO agent_checkpoint(run_id,checkpoint_version,snapshot_json,created_at) VALUES(?,?,?,?)",
                run.getId(), run.getVersion(), json.write(run), run.getUpdatedAt());
        for (Call call : run.getCalls()) {
            int n = jdbc.update("UPDATE agent_tool_execution SET status=?,snapshot_json=? WHERE run_id=? AND tool_call_id=?",
                    call.getStatus().name(), json.write(call), run.getId(), call.getId());
            if (n == 0) jdbc.update("INSERT INTO agent_tool_execution(run_id,tool_call_id,operation_id,status,snapshot_json) VALUES(?,?,?,?,?)",
                    run.getId(), call.getId(), call.getOperationId(), call.getStatus().name(), json.write(call));
        }
        for (Approval approval : run.getApprovals()) {
            int n = jdbc.update("UPDATE agent_approval SET status=?,version=?,expires_at=?,snapshot_json=? WHERE id=?",
                    approval.getStatus().name(), approval.getVersion(), approval.getExpiresAt(), json.write(approval), approval.getId());
            if (n == 0) jdbc.update("INSERT INTO agent_approval(id,run_id,tool_call_id,status,version,expires_at,snapshot_json) VALUES(?,?,?,?,?,?,?)",
                    approval.getId(), run.getId(), approval.getCallId(), approval.getStatus().name(), approval.getVersion(), approval.getExpiresAt(), json.write(approval));
        }
    }
}
