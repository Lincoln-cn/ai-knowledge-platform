package cn.lincoln.aiplatform.assistant.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import cn.lincoln.aiplatform.assistant.domain.WorkflowNodeExecutionRecord;
import cn.lincoln.aiplatform.assistant.domain.WorkflowNodeExecutionRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** L2 检查点：同进程重试一次，且失败尝试写进 state 的半截键必须被恢复。 */
class LinearWorkflowRetryTest {

  private static final class Start implements NodeExecutor {
    @Override
    public String type() {
      return "START_NODE";
    }

    @Override
    public void execute(WorkflowNodeContext ctx) {}
  }

  private static final class Flaky implements NodeExecutor {
    private final List<String> calls;
    private final boolean retryable;
    private final boolean dirtyState;
    private int attempts;

    Flaky(List<String> calls, boolean retryable, boolean dirtyState) {
      this.calls = calls;
      this.retryable = retryable;
      this.dirtyState = dirtyState;
    }

    @Override
    public String type() {
      return "AI_CHAT_NODE";
    }

    @Override
    public boolean retryable() {
      return retryable;
    }

    @Override
    public void execute(WorkflowNodeContext ctx) {
      attempts++;
      calls.add("attempt-" + attempts);
      if (attempts == 1) {
        if (dirtyState) {
          ctx.state().write("partial", "脏值", KeyUpdate.REPLACE);
        }
        throw new IllegalStateException("第一次失败");
      }
      assertThat(ctx.state().read("partial")).as("重试前必须恢复到检查点，而不是读第一次的半截键").isNull();
      ctx.state().write("ok", "第二次", KeyUpdate.REPLACE);
    }
  }

  @Test
  void retriesOnceAndRestoresStateSnapshot() {
    List<String> calls = new ArrayList<>();
    WorkflowNodeExecutionRepository repo = mock(WorkflowNodeExecutionRepository.class);
    LinearWorkflowExecutor executor =
        new LinearWorkflowExecutor(repo, List.of(new Start(), new Flaky(calls, true, true)));

    FlowState state = executor.executeAndReturn(UUID.randomUUID(), plan(), "in");

    assertThat(calls).containsExactly("attempt-1", "attempt-2");
    assertThat(state.read("ok")).isEqualTo("第二次");
    assertThat(state.read("partial")).as("失败尝试写下的脏键不得留在最终状态里").isNull();
    verify(repo, org.mockito.Mockito.times(2)).save(any(WorkflowNodeExecutionRecord.class));
  }

  @Test
  void doesNotRetryWhenExecutorIsNotRetryable() {
    List<String> calls = new ArrayList<>();
    WorkflowNodeExecutionRepository repo = mock(WorkflowNodeExecutionRepository.class);
    LinearWorkflowExecutor executor =
        new LinearWorkflowExecutor(repo, List.of(new Start(), new Flaky(calls, false, false)));

    assertThatThrownBy(() -> executor.execute(UUID.randomUUID(), plan(), "in"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("第一次失败");
    assertThat(calls).containsExactly("attempt-1");
    // START 已经先记了一条；AI 节点失败后不能再记第二条
    verify(repo, org.mockito.Mockito.times(1)).save(any(WorkflowNodeExecutionRecord.class));
  }

  private static WorkflowCompiler.ExecutionPlan plan() {
    return new WorkflowCompiler.ExecutionPlan(
        List.of(
            new WorkflowCompiler.PlanStep("s", "START_NODE", 0, null),
            new WorkflowCompiler.PlanStep("a", "AI_CHAT_NODE", 1, null)),
        List.of());
  }
}
