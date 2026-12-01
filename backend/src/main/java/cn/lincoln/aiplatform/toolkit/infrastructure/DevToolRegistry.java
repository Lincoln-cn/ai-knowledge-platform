package cn.lincoln.aiplatform.toolkit.infrastructure;

import cn.lincoln.aiplatform.platform.access.ScopeFilter;
import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import cn.lincoln.aiplatform.toolkit.ToolRegistry;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * 开发用的工具注册表（{@code 0.10.x} · S4）：只在 {@code app.toolkit.dev-tools.enabled=true} 时装配。
 *
 * <p>★ <strong>为什么用开关而不是"直接替换 Noop"</strong>：默认部署里"没有工具"必须是可读的读数 （`NoopToolRegistry`
 * 的存在理由）；这个实现给每个会话挂 {@link EchoToolExecutor} 与 {@link SlowToolExecutor}，装上它等于"所有问答都允许模型调工具"。把它做成
 * <b>@Primary + 条件装配</b>， 好处是"开"与"关"只差一个配置，而"关"时的行为与今天逐字相同。
 *
 * <p>★ <strong>权限维度今天恒放行</strong>：两个假工具不碰任何数据，没有"谁能用"的语义；真工具 （S5 之后）必须在这里按 {@code ScopeFilter} 过滤
 * —— 这条写在 {@link ToolRegistry} 的 javadoc 里， 是"看得见就点得动"的唯一保证。
 */
@Component
@Primary
@ConditionalOnProperty(name = "app.toolkit.dev-tools.enabled", havingValue = "true")
public class DevToolRegistry implements ToolRegistry {

  private static final Logger log = LoggerFactory.getLogger(DevToolRegistry.class);

  private final List<ToolExecutor> executors =
      List.of(new EchoToolExecutor(), new SlowToolExecutor(), new PythonToolExecutor());

  /** 装配时留一条读数：`app.toolkit.dev-tools.enabled=true` 到底有没有生效，看这一行。 */
  public DevToolRegistry() {
    log.info(
        "开发工具注册表已装配：{}（开关 app.toolkit.dev-tools.enabled=true）",
        executors.stream().map(ToolExecutor::name).toList());
  }

  @Override
  public List<ToolSpec> visibleTools(UUID modelId, ScopeFilter scope) {
    return executors.stream().map(ToolExecutor::spec).toList();
  }

  @Override
  public ToolExecutor resolve(String name, ScopeFilter scope) {
    return executors.stream().filter(e -> e.name().equals(name)).findFirst().orElse(null);
  }
}
