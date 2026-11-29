package cn.lincoln.aiplatform.platform.retrieval;

import java.util.List;
import java.util.UUID;

/**
 * 检索端口 —— 对话要的是「排好序的分段 + 哪条是直答」，不是命中测试的展示形状。
 *
 * <p>★★ 这个接口为什么存在（{@code #378} 收口时当场暴露的）：{@code RetrievalService} 住在 {@code
 * retrieval.application}，而那个包不在检索模块的暴露面上，{@code ModuleBoundaryTest} 立刻判红 ——
 *
 * <pre>{@code Module 'conversation' depends on non-exposed type
 * cn.lincoln.aiplatform.retrieval.application.RetrievalService within module 'retrieval'}</pre>
 *
 * <p>★ 处置<strong>不是</strong>给 {@code retrieval.application} 开 {@code @NamedInterface}。本仓库对这条路
 * 否定过四次，理由写在 {@link HopDeciderPort}、{@link EntityRecallPort}、{@link QueryUnderstandingPort} 与
 * {@code AppBindingPort} 的 javadoc 里，是同一句：<strong>「搬端口而不是给实现开 NamedInterface ——
 * 后者的读数是闸门绿了，前者才是依赖方向真的合法」</strong>。{@code AiChatNodeExecutor} 的注释还记着那次的教训： 「后来不得不把实现类开成
 * {@code @NamedInterface}」，于是那一条边至今说不清是"允许"还是"漏过了"。
 *
 * <p>所以：<strong>跨模块 SPI 放 {@code platform}、实现放提供方模块</strong>。对话侧只认识本接口，不 import 检索模块的任何内部类型；{@code
 * RetrievalService} 实现它，命中测试仍用它自己的完整类型（{@code HitTestQuery} → {@code HitTestView}，那是展示形状，不该往
 * platform 里搬）。
 *
 * <p>★ 本接口只有<strong>一个</strong>方法，是有意的：端口一旦长出第二个方法，就说明有第二件事在跨模块共享， 而"两处各写一份"正是 {@code #378}
 * 要根治的病。命中测试要的 trace / detected / degradeLevel 全部留在检索模块内部 —— 它们回答的是"检索为什么长这样"，不是"检索结果是什么"。
 */
public interface SegmentRetrievalPort {

  /**
   * 跑一次检索。
   *
   * @param spec 这次要检索什么、按什么口径（见 {@link Spec}）
   * @return 排好序的分段（带卡片与渠道）+ 命中时的那条直答型问答对（没有则为 {@code null}）
   */
  Outcome retrieve(Spec spec);

  /**
   * 阈值用在哪一步。
   *
   * <p>★★ 两种口径<strong>必须分开</strong>，不能取其一当"统一行为"：
   *
   * <ul>
   *   <li>{@link #HIT_TEST}：阈值只作为向量召回的入口参数（{@code vectorSearch(..., threshold)}）。
   *       命中测试要回答的是"按这个阈值能召回什么"，所以它<strong>不</strong>在结果上再做一次过滤 —— 否则"把阈值调到 0.9
   *       应该一条都没有"这件事在界面上看不出来。
   *   <li>{@link #CONVERSATION}：<strong>两段式</strong>（{@code #187}）。先按入口阈值收候选、但不立即丢弃，
   *       等卡片取回来之后<strong>按域</strong>判：共用库的分段要过阈值，会话附件不吃阈值（用户刚上传的东西， 语义相似度天然低，卡在 0.6
   *       会让"我刚传的文件"永远搜不到）。判定的两段必须这样分，因为 {@code Scored} 不带"这条属于哪个域"的信息，边收边丢就再也分不出来了。
   * </ul>
   */
  enum ThresholdPolicy {
    /** 阈值只影响向量召回入口，结果不再后置过滤。 */
    HIT_TEST,
    /** 两段式：先收候选，取回卡片后按域判（会话域不吃阈值）。 */
    CONVERSATION
  }

  /**
   * 一次检索的请求 —— <strong>唯一的那一份</strong>。
   *
   * <p>★★ 它存在的理由只有一条（{@code #378}）：检索策略在 0.9.8 之前有<strong>两套</strong> —— 命中测试走 {@code
   * RetrievalService}（四路 + 配额合并 + 重排），对话走 {@code ChatService}（两路、无配额合并）。两套的差别
   * 不是"谁更简"，而是<strong>同一句问话在两个入口召回的东西不一样</strong>，于是 B1/B3 的读数测的不是用户拿到的东西。 收敛到一处之后，"加第五路"只改一个地方。
   *
   * <p>字段与 {@code HitTestQuery} <strong>同名同义</strong>（{@code mode}/{@code threshold}/{@code
   * topN}/…）， 连 {@code ...OrDefault()} 这些访问器都照抄 —— 这不是复制粘贴的偷懒，而是让搬运检索主体时<strong>一行逻辑都不用改</strong>：
   * 搬迁本身已经够危险了，不该再叠加"把 {@code request.question()} 改成 {@code request.query()} 时漏了一处"这种风险。
   *
   * <p>★ 与命中测试的差别只在最后三个字段：命中测试没有会话（{@code conversationId = null}）、个人库不参与 （{@code includePersonal =
   * false}）、阈值只当"向量召回的入口参数"（{@link ThresholdPolicy#HIT_TEST}）； 对话相反，且阈值要<strong>两段式</strong>判 —— 见
   * {@link ThresholdPolicy}。
   *
   * @param conversationId 会话 id（对话链路用来把会话附件并进可见范围）；命中测试为 {@code null}
   * @param includePersonal 是否把"我的资料"（个人库）并入范围；命中测试恒 false
   * @param thresholdPolicy 阈值怎么用 —— 见 {@link ThresholdPolicy}
   * @param scope 已经解析好的可见范围；{@code null} 表示"让检索服务自己解析"
   */
  record Spec(
      String mode,
      Double threshold,
      Integer topN,
      String noRefStrategy,
      List<UUID> kbIds,
      String question,
      Integer queryCount,
      Boolean decomposeEnabled,
      Integer maxSubQuestions,
      Boolean multiHopEnabled,
      Integer maxHops,
      Boolean rerankListwise,
      UUID conversationId,
      boolean includePersonal,
      ThresholdPolicy thresholdPolicy,
      RetrievalScope scope) {

    public RetrievalMode modeOrDefault() {
      return RetrievalMode.parse(mode);
    }

    public double thresholdOrDefault() {
      return threshold == null ? 0.6 : threshold;
    }

    public int topNOrDefault() {
      return topN == null ? 5 : topN;
    }

    /** 与命中测试的缺省同值（{@code 10 §3.4.2}：{@code 0} = 不做，{@code 1} = 只改写）。 */
    public int queryCountOrDefault() {
      return queryCount == null ? 3 : queryCount;
    }

    public boolean decomposeEnabledOrDefault() {
      return decomposeEnabled == null || decomposeEnabled;
    }

    /** 与 {@code RetrievalParams.DEFAULT_MAX_SUB_QUESTIONS} 同值（{@code #297}）。 */
    public int maxSubQuestionsOrDefault() {
      return maxSubQuestions == null ? RetrievalParams.DEFAULT_MAX_SUB_QUESTIONS : maxSubQuestions;
    }

    public boolean multiHopEnabledOrDefault() {
      return multiHopEnabled != null && multiHopEnabled;
    }

    /** 与 {@code RetrievalParams.DEFAULT_MAX_HOPS} 同值。 */
    public int maxHopsOrDefault() {
      return maxHops == null ? RetrievalParams.DEFAULT_MAX_HOPS : maxHops;
    }

    /** 沿用命中测试的默认值（{@code 10 §3.4.2}：默认关，成本留给想付的人）。 */
    public ThresholdPolicy thresholdPolicyOrDefault() {
      return thresholdPolicy == null ? ThresholdPolicy.HIT_TEST : thresholdPolicy;
    }
  }

  /**
   * 一条检索结果。
   *
   * <p>★ 它<strong>只</strong>带排名、卡片与渠道，不带"第几条"这种展示序号 —— 命中测试的 {@code HitTestView.Item} 是展示形状（带
   * rank），对话要的是 {@code SourceRef}（带文档 id / 库 id / 密级）。两种形状都从 本类型翻，谁也别想替对方定形状。
   *
   * @param channels 这条候选是被哪几路捞上来的（{@code vector}/{@code text}/{@code entity}/{@code
   *     relation}/{@code qa}），顺序由检索服务固定 —— 命中测试界要靠它说清"这条只被关系路捞上来"
   */
  record Ranked(UUID segmentId, SegmentSearchPort.Card card, double score, List<String> channels) {}

  /**
   * 检索的一个阶段耗时。
   *
   * <p>★ 为什么它进了共享内核（2026-11-29，与 {@link Outcome#stages()} 同批）：此前分段耗时只出现在命中测试的回包里， 对话链路只有服务端日志 ——
   * 于是"这条回答慢在哪"在生产上查不到，而 {@code ROADMAP §11.67} 第 ④ 条写的是
   * <strong>「检索分段耗时进回包与日志」</strong>，回包那半只做了命中测试。
   *
   * <p>★ 与 {@code HitTestView.Stage} 同名同形，<strong>不是</strong>复制粘贴的懒：命中测试那份是展示形状（会随界面变），
   * 这份是跨模块契约（只随读数口径变）。让对话侧 import 检索模块的展示类型，等于把界面的形状钉进依赖方向。
   *
   * @param name 阶段名（中文，与日志里那一行同词 —— 两边对不上就没法交叉核对）
   * @param ms 该阶段累计毫秒（多路并行与多跳会重复进入同一段，所以是累加值）
   * @param count 进入次数（{@code > 1} 说明这段被重复跑了，那本身就是读数）
   */
  record Stage(String name, long ms, int count) {}

  /**
   * 检索的产出。
   *
   * <p>★ 两个分量变成三个（2026-11-29）：前两个是"检索拿到了什么"，第三个是"检索把时间花在哪了"。
   *
   * <p>★ <strong>为什么前两个仍然不带 trace / detected / degradeLevel</strong>：那些回答的是"检索为什么长这样"，
   * 属于检索模块内部的解释；而<strong>阶段耗时不是解释，是成本账</strong> —— 它要落库、要按天聚合、要能回答 "重排是不是一直占
   * 60%"。这两类东西该分开：一个留在模块内部，一个必须跨模块。
   *
   * @param hits 排好序的分段（已过阈值、已去重、已按配额合并）
   * @param directAnswer 命中即可原样回复的那条问答对；没有则为 {@code null}。★ 它是<strong>排在明细之外</strong>单独给的：
   *     明细有条数上限（{@code QA_DETAIL_LIMIT = 5}），一条最相关的直答完全可能排不进明细，让调用方从明细里挑 会让这个开关时而生效、时而不生效且看不出来
   * @param stages 本轮的阶段耗时（按首次出现顺序）。★ 明细之和通常<strong>小于</strong>整轮耗时 —— 差额正是没被任何阶段
   *     覆盖的那部分（生成、写库、网络），这个差额本身就是读数，不许把它摊进某个阶段
   */
  record Outcome(List<Ranked> hits, QaRecallPort.Match directAnswer, List<Stage> stages) {

    /** 无命中也无阶段（装配缺失等早退路径）。 */
    public static Outcome empty() {
      return new Outcome(List.of(), null, List.of());
    }

    /** 有命中但没有直答。 */
    public static Outcome of(List<Ranked> hits) {
      return new Outcome(hits, null, List.of());
    }

    /** 带阶段耗时。 */
    public static Outcome withStages(
        List<Ranked> hits, QaRecallPort.Match directAnswer, List<Stage> stages) {
      return new Outcome(hits, directAnswer, stages == null ? List.of() : stages);
    }
  }
}
