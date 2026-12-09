package cn.lincoln.aiplatform.toolkit.springai;

import cn.lincoln.aiplatform.platform.ask.AskQuestionBridge;
import cn.lincoln.aiplatform.platform.domain.AuditLogPort;
import cn.lincoln.aiplatform.platform.model.SubagentChatPort;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import cn.lincoln.aiplatform.toolkit.springai.outbound.OutboundGuard;
import cn.lincoln.aiplatform.toolkit.springai.outbound.OutboundToolGuard;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.agent.tools.AskUserQuestionTool;
import org.springaicommunity.agent.tools.AutoMemoryTools;
import org.springaicommunity.agent.tools.BraveWebSearchTool;
import org.springaicommunity.agent.tools.FileSystemTools;
import org.springaicommunity.agent.tools.GlobTool;
import org.springaicommunity.agent.tools.GrepTool;
import org.springaicommunity.agent.tools.ShellTools;
import org.springaicommunity.agent.tools.SmartWebFetchTool;
import org.springaicommunity.agent.tools.TodoWriteTool;
import org.springaicommunity.agent.tools.task.TaskOutputTool;
import org.springaicommunity.agent.tools.task.TaskTool;
import org.springaicommunity.agent.tools.task.repository.DefaultTaskRepository;
import org.springaicommunity.agent.tools.task.repository.TaskRepository;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.resolution.ToolCallbackResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 社区工具集的装配（{@code 0.15.0 · A5}）。
 *
 * <p>★ 默认关闭：{@code app.toolkit.community.enabled=true} 才装配。工具是"模型能对这台机器做的事"， 不能因为引了依赖就自动放开；Bash
 * 还默认不装配（要显式 {@code shell-enabled=true}），因为本地 shell 不限制访问范围。
 *
 * <p>★ 工具对象不在这里长期持有（TodoWrite 例外，它按会话保存待办清单）；文件/检索工具每次调用 用当前会话的工作区新建，靠 {@link InvocationScope} 拿会话
 * id。
 */
@Configuration
@ConditionalOnProperty(prefix = "app.toolkit.community", name = "enabled", havingValue = "true")
public class SpringAiCommunityToolsConfiguration {

  private static final Logger log =
      LoggerFactory.getLogger(SpringAiCommunityToolsConfiguration.class);

  @Bean
  CommunityToolSet communityToolSet(
      CommunityWorkspace workspace,
      @Value("${app.toolkit.community.max-glob-results:1000}") int maxGlobResults,
      @Value("${app.toolkit.community.max-grep-results:200}") int maxGrepResults,
      @Value("${app.toolkit.community.shell-enabled:false}") boolean shellEnabled,
      @Value("${app.toolkit.community.shell-image:}") String shellImage,
      @Value("${app.toolkit.community.web-fetch-enabled:false}") boolean webFetchEnabled,
      @Value("${app.toolkit.community.memory-enabled:false}") boolean memoryEnabled,
      @Value("${app.toolkit.community.task-enabled:false}") boolean taskEnabled,
      @Value("${app.toolkit.community.brave-api-key:}") String braveApiKey,
      @Value("${app.toolkit.community.outbound-allowlist:}") String outboundAllowlist,
      @Value("${app.toolkit.community.skills-enabled:false}") boolean skillsEnabled,
      @Value("${app.toolkit.community.skills-dirs:}") String skillsDirs,
      ChatClient.Builder chatClientBuilder,
      ObjectProvider<SubagentChatPort> subagentChat,
      ToolCallbackResolver toolCallbackResolver,
      AskQuestionBridge askQuestionBridge,
      AuditLogPort auditLog) {
    List<ToolExecutor> executors = new ArrayList<>();

    // ★ 文件工具必须按会话缓存：Write/Edit 依赖实例记住 Read 过哪些文件，每次新建会让
    // “先 Read 后 Write”永远失败。缓存的生命周期与会话目录一致。
    Map<UUID, FileSystemTools> fileTools = new ConcurrentHashMap<>();
    Map<UUID, GrepTool> grepTools = new ConcurrentHashMap<>();
    Map<UUID, GlobTool> globTools = new ConcurrentHashMap<>();

    executors.addAll(
        SpringAiToolAdapter.adaptAll(
            () ->
                fileTools.computeIfAbsent(
                    workspace.currentConversationId(),
                    ignored ->
                        FileSystemTools.builder()
                            .workingDirectory(workspace.currentPath())
                            .allowedDirectory(workspace.currentPath())
                            .build())));

    executors.addAll(
        SpringAiToolAdapter.adaptAll(
            () ->
                grepTools.computeIfAbsent(
                    workspace.currentConversationId(),
                    ignored ->
                        GrepTool.builder()
                            .workingDirectory(workspace.currentPath())
                            .maxOutputLength(maxGrepResults)
                            .build())));

    executors.addAll(
        SpringAiToolAdapter.adaptAll(
            () ->
                globTools.computeIfAbsent(
                    workspace.currentConversationId(),
                    ignored ->
                        GlobTool.builder()
                            .workingDirectory(workspace.currentPath())
                            .maxDepth(20)
                            .maxResults(maxGlobResults)
                            .build())));

    Map<UUID, TodoWriteTool> todos = new ConcurrentHashMap<>();
    executors.addAll(
        SpringAiToolAdapter.adaptAll(
            () -> {
              var request = InvocationScope.current();
              UUID conversationId =
                  request == null || request.conversationId() == null
                      ? new UUID(0, 0)
                      : request.conversationId();
              return todos.computeIfAbsent(
                  conversationId,
                  ignored ->
                      TodoWriteTool.builder()
                          .todoEventHandler(list -> log.debug("待办清单已更新：{} 项", list.todos().size()))
                          .build());
            }));

    AskUserQuestionTool.QuestionHandler questionHandler =
        questions ->
            askQuestionBridge.ask(
                questions.stream()
                    .map(
                        q ->
                            new AskQuestionBridge.Question(
                                q.header(),
                                q.question(),
                                Boolean.TRUE.equals(q.multiSelect()),
                                q.options() == null
                                    ? java.util.List.of()
                                    : q.options().stream()
                                        .map(
                                            o ->
                                                new AskQuestionBridge.Option(
                                                    o.label(), o.description()))
                                        .toList()))
                    .toList());
    executors.addAll(
        SpringAiToolAdapter.adaptAll(
            () -> AskUserQuestionTool.builder().questionHandler(questionHandler).build()));

    if (skillsEnabled) {
      List<String> dirs = parseHosts(skillsDirs);
      if (dirs.isEmpty()) {
        log.warn("Skills 已开启但没有配置 skills-dirs，不装配");
      } else {
        try {
          executors.addAll(
              SpringAiToolAdapter.adaptCallbacks(
                  List.of(
                      org.springaicommunity.agent.tools.SkillsTool.builder()
                          .workspace(workspace.currentWorkspace())
                          .addSkillsDirectories(dirs)
                          .build())));
        } catch (IllegalArgumentException e) {
          log.warn("Skills 目录里没有可用技能，跳过装配：{}", e.getMessage());
        }
      }
    }

    if (memoryEnabled) {
      executors.addAll(
          SpringAiToolAdapter.adaptAll(
              () ->
                  AutoMemoryTools.builder()
                      .memoriesDir(workspace.currentPath().resolve("memory"))
                      .build()));
    }

    if (taskEnabled) {
      TaskRepository taskRepository = new DefaultTaskRepository();
      executors.addAll(
          SpringAiToolAdapter.adaptCallbacks(
              List.of(
                  TaskTool.builder()
                      .subagentTypes(
                          PromptSubagent.type(
                              subagentChat == null ? null : subagentChat.getIfAvailable(),
                              chatClientBuilder))
                      .subagentReferences(PromptSubagent.reference())
                      .taskRepository(taskRepository)
                      .build(),
                  TaskOutputTool.builder().taskRepository(taskRepository).build())));
    }

    List<String> outboundHosts = parseHosts(outboundAllowlist);
    if (webFetchEnabled) {
      if (outboundHosts.isEmpty()) {
        log.warn("WebFetch 已开启但出站白名单为空，按 fail-closed 不装配");
      } else {
        executors.addAll(
            SpringAiToolAdapter.adaptAll(
                () ->
                    new cn.lincoln.aiplatform.toolkit.springai.builtin.WebFetchTool(
                        SmartWebFetchTool.builder(chatClientBuilder.build()).build(),
                        outboundHosts)));
      }
    }

    if (!braveApiKey.isBlank()) {
      if (!allows(outboundHosts, "api.search.brave.com")) {
        log.warn("WebSearch 已配置 key，但出站白名单不含 api.search.brave.com，不装配");
      } else {
        executors.addAll(
            SpringAiToolAdapter.adaptAll(
                () -> BraveWebSearchTool.builder(braveApiKey).resultCount(8).build()));
      }
    }

    if (shellEnabled) {
      executors.addAll(
          SpringAiToolAdapter.adaptAll(
              () -> {
                if (shellImage.isBlank()) {
                  log.warn("Bash 使用本地 shell（未配置 shell-image）；本地 shell 不限制访问范围，只应在受控环境打开");
                  return ShellTools.builder()
                      .workspace(
                          org.springaicommunity.agent.common.workspace.Workspace.local(
                              workspace.currentPath()))
                      .build();
                }
                var backend =
                    org.springaicommunity.agent.exec.docker.DockerCliExecBackend.builder()
                        .image(shellImage)
                        .mount(workspace.currentPath(), "/workspace")
                        .containerWorkingDirectory("/workspace")
                        .build();
                return ShellTools.builder().execBackend(backend).build();
              }));
    }

    // ★ C5：WebFetch 在工具内部校验；这里给 WebSearch / Bash 补同一张白名单与拒绝审计。
    //   白名单为空时 OutboundGuard 本身 fail-closed，所有出站都拒绝。
    List<ToolExecutor> guarded =
        OutboundToolGuard.wrap(executors, new OutboundGuard(outboundHosts), auditLog);
    log.info(
        "社区工具集已装配：{}（Bash={}）", guarded.stream().map(ToolExecutor::name).toList(), shellEnabled);
    return new CommunityToolSet(guarded);
  }

  @Bean
  CommunityWorkspaceCleaner communityWorkspaceCleaner(
      CommunityWorkspace workspace,
      @Value("${app.toolkit.community.workspace-retention-days:7}") long retentionDays) {
    return new CommunityWorkspaceCleaner(workspace, Duration.ofDays(retentionDays));
  }

  private static List<String> parseHosts(String raw) {
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    return java.util.Arrays.stream(raw.split(","))
        .map(String::trim)
        .filter(value -> !value.isEmpty())
        .toList();
  }

  private static boolean allows(List<String> hosts, String host) {
    return hosts.stream()
        .anyMatch(
            entry -> {
              String value = entry.toLowerCase();
              String target = host.toLowerCase();
              return value.startsWith("*.")
                  ? target.endsWith(value.substring(1))
                  : target.equals(value);
            });
  }

  /** 定期清理会话工作区，避免临时目录无限长。 */
  public static final class CommunityWorkspaceCleaner {
    private final CommunityWorkspace workspace;
    private final Duration retention;

    CommunityWorkspaceCleaner(CommunityWorkspace workspace, Duration retention) {
      this.workspace = workspace;
      this.retention = retention;
    }

    @jakarta.annotation.PostConstruct
    void cleanOnStartup() {
      workspace.cleanup(retention);
    }
  }
}
