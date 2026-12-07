package com.tianji.aigc.loop.support;

import com.tianji.aigc.loop.domain.AgentRun;
import org.springframework.ai.chat.messages.*;

import java.util.List;

import static com.tianji.aigc.loop.domain.AgentRun.*;

public final class LoopMessages {
    private LoopMessages() { }

    public static StoredMessage text(String role, String text) {
        var result = new StoredMessage();
        result.setRole(role);
        result.setText(text);
        return result;
    }

    /** 每次请求模型前，将运行快照中的完整消息序列还原为 Spring AI 消息。 */
    public static List<Message> restore(AgentRun run) {
        return run.getMessages().stream().map(LoopMessages::restore).toList();
    }

    /** 保留各消息角色和工具调用ID；工具结果还原为 ToolResponseMessage，而不是用户文本。 */
    public static Message restore(StoredMessage stored) {
        return switch (stored.getRole()) {
            case "SYSTEM" -> new SystemMessage(stored.getText());
            case "USER" -> new UserMessage(stored.getText());
            case "ASSISTANT" -> new AssistantMessage(stored.getText(), java.util.Map.of(), stored.getToolCalls().stream()
                    .map(c -> new AssistantMessage.ToolCall(c.id(), "function", c.name(), c.arguments())).toList());
            case "TOOL" -> new ToolResponseMessage(stored.getReplies().stream()
                    .map(r -> new ToolResponseMessage.ToolResponse(r.id(), r.name(), r.data())).toList());
            default -> throw new IllegalStateException("未知消息类型: " + stored.getRole());
        };
    }

    /** 将模型消息转换为可序列化数据，同时保留工具请求/响应信息，供保存及重启恢复。 */
    public static StoredMessage store(Message message) {
        var result = text(message.getMessageType().name(), message.getText() == null ? "" : message.getText());
        if (message instanceof AssistantMessage a) result.setToolCalls(a.getToolCalls().stream()
                .map(c -> new ModelToolCall(c.id(), c.name(), c.arguments())).toList());
        if (message instanceof ToolResponseMessage t) result.setReplies(t.getResponses().stream()
                .map(r -> new ToolReply(r.id(), r.name(), r.responseData())).toList());
        return result;
    }
}
