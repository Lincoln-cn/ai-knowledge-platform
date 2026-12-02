/**
 * 工具执行（toolkit）—— 工具清单的过滤、单个工具的执行、工具循环的编排。
 *
 * <p>★ 这个模块<strong>只依赖 {@code platform}</strong>，理由与分层方向有关：
 *
 * <ul>
 *   <li>{@code platform} 提供"工具的形状"（{@code ToolProvider.ToolSpec}）与"可见范围"（{@code ScopeFilter}），
 *       两者都是跨模块的值对象，放在共享内核里；
 *   <li>它<strong>不得依赖 {@code conversation} / {@code assistant} / {@code modelcatalog}</strong> ——
 *       工具是"被问答调用"的一侧， 反向依赖意味着分层塌了。这条边由 {@code ModuleBoundaryTest} 钉死，并配一个故意越界的金丝雀样本。
 * </ul>
 *
 * <p>★ 与 {@code ToolProvider} 的分工要写清楚，否则会出现"两个接口各做一半"：
 *
 * <table border="1">
 *   <caption>谁负责什么</caption>
 *   <tr><th>问题</th><th>回答者</th></tr>
 *   <tr><td>这个模型能声明哪些工具</td><td>{@code platform.model.ToolProvider}</td></tr>
 *   <tr><td>这个用户能看见哪些工具</td><td>{@link cn.lincoln.aiplatform.toolkit.ToolRegistry#visibleTools}</td></tr>
 *   <tr><td>模型发出的一次调用怎么跑</td><td>{@link cn.lincoln.aiplatform.toolkit.ToolExecutor}</td></tr>
 *   <tr><td>"要不要再调一次"的循环</td><td>{@code ToolLoop}（半步 1 的第二步建）</td></tr>
 * </table>
 *
 * <p>★ 今天（半步 1 的骨架阶段）只有 {@link cn.lincoln.aiplatform.toolkit.infrastructure.NoopToolRegistry} 一个实现，
 * 它恒返回空表。这与 {@code platform.infrastructure.NoopToolProvider} 的理由相同：<strong>装配一个"明确没有工具"的实现，
 * 比"谁都没实现"多一个可断言的读数</strong>——后者会让"没工具"与"有人忘了装配"长得一模一样，那正是本项目反复记录的 {@code silent-failure}。
 *
 * <p>依赖：{@code platform}。
 */
@ApplicationModule(allowedDependencies = {"platform"})
package cn.lincoln.aiplatform.toolkit;

import org.springframework.modulith.ApplicationModule;
