package cn.lincoln.aiplatform.toolkit.springai;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.platform.model.SubagentChatPort;
import cn.lincoln.aiplatform.toolkit.ToolCallContext;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springaicommunity.agent.common.task.subagent.SubagentDefinition;
import org.springaicommunity.agent.common.task.subagent.SubagentType;
import org.springaicommunity.agent.common.task.subagent.TaskCall;

/** 子代理必须用“这一轮应用选的模型”，而不是部署级默认模型。 */
class PromptSubagentTest {

  @AfterEach
  void clear() {
    ToolCallContext.clear();
  }

  @Test
  void usesTheModelOfTheCurrentTurn() {
    UUID modelId = UUID.randomUUID();
    AtomicReference<UUID> seen = new AtomicReference<>();
    SubagentChatPort port =
        (id, system, user) -> {
          seen.set(id);
          return "子代理回答：" + user;
        };

    SubagentType type = PromptSubagent.type(port, null);
    SubagentDefinition definition = type.resolver().resolve(PromptSubagent.reference());
    ToolCallContext.setModelId(modelId);

    String text =
        type.executor()
            .execute(new TaskCall("看看这段", "把这段材料归纳成三点", "general", null, null, false), definition);

    assertThat(seen.get()).isEqualTo(modelId);
    assertThat(text).isEqualTo("子代理回答：把这段材料归纳成三点");
  }
}
