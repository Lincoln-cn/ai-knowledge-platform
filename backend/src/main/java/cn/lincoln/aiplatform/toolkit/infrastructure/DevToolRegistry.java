package cn.lincoln.aiplatform.toolkit.infrastructure;

import cn.lincoln.aiplatform.platform.access.ScopeFilter;
import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import cn.lincoln.aiplatform.toolkit.ToolCatalogPort;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import cn.lincoln.aiplatform.toolkit.ToolRegistry;
import cn.lincoln.aiplatform.toolkit.function.FunctionLibraryRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/**
 * 开发用的工具注册表（{@code 0.10.x} · S4，{@code 0.10.x} · 工具绑定后按登记表过滤）。
 *
 * <p>★ <strong>为什么用开关而不是"直接替换 Noop"</strong>：默认部署里"没有工具"必须是可读的读数 （`NoopToolRegistry`
 * 的存在理由）；这个实现给每个会话挂 {@link EchoToolExecutor}、{@link SlowToolExecutor} 与 {@link
 * PythonToolExecutor}，装上它等于"所有问答都允许模型调工具"。把它做成 <b>@Primary + 条件装配</b>，
 * 好处是"开"与"关"只差一个配置，而"关"时的行为与今天逐字相同。
 *
 * <p>★ <strong>登记表与执行器是两层</strong>：执行器是代码里的实现，{@code tk_tool} 是"允许被放出"的名单。 这里按名单过滤 ——
 * 管理端停用一个工具后，模型下一轮就看不到它，而不是"看得见但点了报错"。 名单**读不到**（旧库还没跑迁移）时按"全部放行"处理并留一条 warn：宁可保持旧行为，也不让问答悄悄失去工具。
 *
 * <p>★ <strong>权限维度今天仍恒放行</strong>：三个内置工具不碰业务数据；按应用绑定属于 {@code as_assistant_tool}（{@code
 * ChatService} 在调用方线程过滤），真正的数据级过滤在接真工具时补。
 */
@Component
@Primary
@ConditionalOnProperty(name = "app.toolkit.dev-tools.enabled", havingValue = "true")
public class DevToolRegistry implements ToolRegistry {

  private static final Logger log = LoggerFactory.getLogger(DevToolRegistry.class);

  private final List<ToolExecutor> executors;

  private ToolCatalogPort catalog;

  /**
   * 函数库（{@code 0.19.0} · C3）。可空：只装配单测或没跑 V159 的旧库不会因此起不来。
   *
   * <p>★ 函数库<strong>不经过</strong> {@code tk_tool} 的启停名单：{@code tk_function.enabled} 就是它的开关。
   * 两套开关叠在一起，停用后“到底是哪一边拦的”会在排障时说不清。
   */
  private FunctionLibraryRegistry functions;

  /**
   * ★ 额外工具由 Spring 收集（{@code List<ToolExecutor>}）：图谱的 {@code graph_neighbors} 住在 {@code graph} 模块，
   * 它实现 {@link ToolExecutor} 就会被收进来 —— 本类不反向 import 任何业务模块（那会违反模块边界）。
   *
   * <p>装配时留一条读数：`app.toolkit.dev-tools.enabled=true` 到底有没有生效、收到了哪些工具，看这一行。
   */
  public DevToolRegistry(
      @Autowired(required = false) List<ToolExecutor> extra,
      @Autowired(required = false)
          cn.lincoln.aiplatform.toolkit.springai.CommunityToolSet community) {
    List<ToolExecutor> all =
        new ArrayList<>(
            cn.lincoln.aiplatform.toolkit.springai.SpringAiToolAdapter.adaptAll(
                cn.lincoln.aiplatform.toolkit.springai.builtin.EchoTool::new));
    all.addAll(
        cn.lincoln.aiplatform.toolkit.springai.SpringAiToolAdapter.adaptAll(
            cn.lincoln.aiplatform.toolkit.springai.builtin.SlowTool::new));
    all.addAll(
        cn.lincoln.aiplatform.toolkit.springai.SpringAiToolAdapter.adaptAll(
            cn.lincoln.aiplatform.toolkit.springai.builtin.PythonTool::new));
    if (community != null) {
      all.addAll(community.executors());
    }
    if (extra != null) {
      all.addAll(extra);
    }
    this.executors = List.copyOf(all);
    log.info(
        "开发工具注册表已装配：{}（开关 app.toolkit.dev-tools.enabled=true）",
        executors.stream().map(ToolExecutor::name).toList());
  }

  /**
   * 工具登记表（可空：单测与旧部署里没有它）。
   *
   * @param catalog 登记表
   */
  @Autowired(required = false)
  public void setCatalog(ToolCatalogPort catalog) {
    this.catalog = catalog;
  }

  /** 函数库是可选依赖：迁移没跑或单测里没有它时，注册表行为与旧版完全一致。 */
  @Autowired(required = false)
  public void setFunctions(FunctionLibraryRegistry functions) {
    this.functions = functions;
  }

  @Override
  public List<ToolSpec> visibleTools(UUID modelId, ScopeFilter scope) {
    Map<String, String> permissions = permissionCodes();
    List<ToolSpec> builtins =
        permissions == null
            ? executors.stream().map(ToolExecutor::spec).toList()
            : executors.stream()
                .filter(e -> permissions.containsKey(e.name()))
                .filter(e -> allowed(permissions.get(e.name()), scope))
                .map(ToolExecutor::spec)
                .toList();
    if (functions == null) {
      return builtins;
    }
    return java.util.stream.Stream.concat(
            builtins.stream(), functions.enabled().stream().map(ToolExecutor::spec))
        .toList();
  }

  @Override
  public ToolExecutor resolve(String name, ScopeFilter scope) {
    if (name != null && name.startsWith("fn_") && functions != null) {
      return functions.find(name);
    }
    Map<String, String> permissions = permissionCodes();
    if (permissions != null
        && (!permissions.containsKey(name) || !allowed(permissions.get(name), scope))) {
      return null;
    }
    return executors.stream().filter(e -> e.name().equals(name)).findFirst().orElse(null);
  }

  /**
   * 已放出的工具 → 需要的权限点（空白 = 不锁）；{@code null} = 登记表读不到 ⇒ 调用方按"全部放行"。
   *
   * <p>★ 空 map 与 null 的差别是语义：空 map = 全部停用（谁也别想用），null = 不知道（保持旧行为）。
   */
  private Map<String, String> permissionCodes() {
    if (catalog == null) {
      return null;
    }
    try {
      return catalog.entries().stream()
          .filter(ToolCatalogPort.ToolEntry::enabled)
          .collect(
              Collectors.toMap(
                  ToolCatalogPort.ToolEntry::code,
                  e -> e.permissionCode() == null ? "" : e.permissionCode(),
                  (a, b) -> a));
    } catch (DataAccessException e) {
      log.warn("工具登记表不可读，按「全部放行」处理（迁移没跑？）：{}", e.getMessage());
      return null;
    }
  }

  /** ★ 空白权限点 = 不锁；非空则必须由当前令牌持有，scope 缺失一律拒绝（fail-closed）。 */
  private static boolean allowed(String permission, ScopeFilter scope) {
    if (permission == null || permission.isBlank()) {
      return true;
    }
    return scope != null
        && scope.myPermissions() != null
        && scope.myPermissions().contains(permission);
  }
}
