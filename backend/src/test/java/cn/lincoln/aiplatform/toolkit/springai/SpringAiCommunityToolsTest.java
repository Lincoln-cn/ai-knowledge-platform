package cn.lincoln.aiplatform.toolkit.springai;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.InvocationResult;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SpringAiCommunityToolsTest {

  @TempDir Path root;

  @Test
  void builtCallbacksCanBeAdaptedWithoutAnObject() {
    org.springframework.ai.tool.ToolCallback callback =
        org.springaicommunity.agent.tools.SkillsTool.builder()
            .workspace(org.springaicommunity.agent.common.workspace.Workspace.local(root))
            .addSkill("demo", "示例技能", "# demo\n\n这是一个测试技能。")
            .build();
    java.util.List<cn.lincoln.aiplatform.toolkit.ToolExecutor> executors =
        SpringAiToolAdapter.adaptCallbacks(java.util.List.of(callback));
    assertThat(executors).isNotEmpty();
    assertThat(executors.getFirst().spec().name()).isNotBlank();
  }

  @Test
  void fileToolsAreIsolatedByConversation() {
    CommunityWorkspace workspace = new CommunityWorkspace(root.toString());
    CommunityToolSet set =
        new SpringAiCommunityToolsConfiguration()
            .communityToolSet(
                workspace, 100, 50, false, "", false, false, true, "", "", false, "", null, null,
                null, null, null);
    assertThat(set.executors())
        .extracting(ToolExecutor::name)
        .contains("Read", "Write", "Edit", "Grep", "Glob", "TodoWrite", "Task", "TaskOutput");

    UUID conversationA = UUID.randomUUID();
    UUID conversationB = UUID.randomUUID();
    UUID user = UUID.randomUUID();

    invoke(set, conversationA, user, "Write", Map.of("filePath", "note.txt", "content", "A"));
    invoke(set, conversationB, user, "Write", Map.of("filePath", "note.txt", "content", "B"));

    assertThat(invoke(set, conversationA, user, "Read", Map.of("filePath", "note.txt")).text())
        .contains("A");
    assertThat(invoke(set, conversationB, user, "Read", Map.of("filePath", "note.txt")).text())
        .contains("B");
  }

  private static InvocationResult invoke(
      CommunityToolSet set, UUID conversationId, UUID user, String name, Map<String, Object> args) {
    ToolExecutor executor =
        set.executors().stream()
            .filter(candidate -> candidate.name().equals(name))
            .findFirst()
            .orElseThrow();
    return executor.invoke(
        new InvocationRequest(
            UUID.randomUUID().toString(),
            name,
            args,
            user,
            ClassificationLevel.INTERNAL,
            conversationId));
  }
}
