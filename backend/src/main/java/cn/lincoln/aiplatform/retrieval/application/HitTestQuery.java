package cn.lincoln.aiplatform.retrieval.application;

import cn.lincoln.aiplatform.platform.retrieval.RetrievalMode;
import java.util.List;
import java.util.UUID;

/**
 * 命中测试的请求（契约 {@code HitTestRequest}）。
 *
 * <p>★ {@code mode} 收成 <strong>String</strong> 而不是枚举：契约是字符串 （{@code 'VECTOR' | 'FULLTEXT' |
 * 'HYBRID'}），交给 Jackson 直接映射枚举时， 一个拼错的值会变成 Jackson 那句面向开发者的报错；而这里要的是<strong>面向用户的</strong> "检索模式只支持
 * VECTOR / FULLTEXT / HYBRID，收到：xxx"（{@link RetrievalMode#parse}）。
 *
 * <p>★ 三个数值字段可空并各有默认值（{@code HYBRID / 0.6 / 5}）—— 与 mock 的 {@code findParams}
 * 逐字一致。两边默认值不同的话，症状是"演示时好用、部署后不一样"。
 *
 * <p>★ 查询理解那三个字段（{@code 10 §8.1} 新增）也是<strong>全部可选</strong>：不传 = 按上面的默认值， 于是"老前端 +
 * 新后端"照常工作（冻结契约下只加可选字段）。
 *
 * @param noRefStrategy 无引用时的策略：命中测试<strong>不用它</strong>（那是问答那侧的口径）， 收下来只为让请求体形状与契约一致，免得前端"少传一个字段"就撞
 *     400
 * @param kbIds 限定知识库；不传 = 全部可见
 * @param queryCount 查询理解每条查询数（{@code 0} = 不做，{@code 1} = 只改写）；缺省 {@value #DEFAULT_QUERY_COUNT}
 * @param decomposeEnabled 是否允许拆子问题；缺省 true
 * @param maxSubQuestions 子问题数上限；缺省 {@value #DEFAULT_MAX_SUB_QUESTIONS}
 * @param multiHopEnabled 是否开启多跳（{@code 10 §3.4.2}）；缺省 <strong>false</strong>
 * @param maxHops 多跳轮数上限（含首轮）；缺省 {@value #DEFAULT_MAX_HOPS}，硬顶 {@value #MAX_HOPS_CAP}
 * @param diagnosticTopN 诊断口径的条数（{@code #344}）；缺省 {@code null} = 按 {@link #topN} 的 {@value
 *     #MAX_TOP_N} 上限走。上限 {@value #MAX_DIAGNOSTIC_TOP_N}
 */
public record HitTestQuery(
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
    Integer diagnosticTopN) {

  /**
   * 展示口径的 TopN 上限（1–20），与 mock 的 PUT 校验一致。
   *
   * <p>★ {@code #344}：这个上限是为<strong>页面展示</strong>定的（一次返回给界面的条数）。 它曾经同时充当诊断上限，于是「第 21 位以后」在读数里叫「不在前
   * 20」—— 排序问题与召回问题分不开。 现在诊断口径走 {@link #MAX_DIAGNOSTIC_TOP_N} / {@code diagnosticTopN}，两者不共用一把尺子。
   */
  public static final int MAX_TOP_N = 20;

  /**
   * 诊断口径的 TopN 上限（{@code #344}）。
   *
   * <p>★ 为什么不是无限：诊断也是走同一条真检索链路，一次拉几百条会把延迟抬起来； 200 足够把"不在前 20"拆成"在 21–50 / 51–200 / 不在前
   * 200"三组（本轮要的就是这个分辨率）。
   *
   * <p>★ 它与 {@link #MAX_TOP_N} 的差别<strong>不是"谁更宽"</strong>，而是语义：一个回答"界面显示几条"，
   * 一个回答"为了判断是排序还是召回，我要看多深"。
   */
  public static final int MAX_DIAGNOSTIC_TOP_N = 200;

  /** 查询理解条数的默认值与上限（{@code 10 §8.1} / {@code §6.2} 第 3 项）—— 与 mock 的 {@code findParams} 逐字一致。 */
  public static final int DEFAULT_QUERY_COUNT = 3;

  public static final int MAX_QUERY_COUNT = 5;

  /** 子问题上限的默认值与上限（{@code 10 §8.1} / {@code §6.2} 第 2 项）。 */
  public static final int DEFAULT_MAX_SUB_QUESTIONS = 3;

  public static final int MAX_SUB_QUESTIONS_CAP = 5;

  /** 多跳的默认值与硬顶（{@code 10 §6.2} 第 5 项 / {@code §3.4.2}：默认 2＜含首轮＞，上限 3）。 */
  public static final int DEFAULT_MAX_HOPS = 2;

  public static final int MAX_HOPS_CAP = 3;

  public RetrievalMode modeOrDefault() {
    return RetrievalMode.parse(mode);
  }

  public double thresholdOrDefault() {
    return threshold == null ? 0.6 : threshold;
  }

  public int topNOrDefault() {
    return topN == null ? 5 : topN;
  }

  /**
   * 这次请求实际要的条数：给了 {@code diagnosticTopN} 就用它，否则用展示口径的 {@code topN}。
   *
   * <p>★ 只在这里做一次合并，{@code RetrievalService.specOf} 直接用它的结果 —— 两处各判一次 是"改了一处忘了另一处"的入口。
   */
  public int diagnosticTopNOrDefault() {
    return diagnosticTopN == null ? topNOrDefault() : diagnosticTopN;
  }

  /** {@code 0} = 不做查询理解（直接用原始问题）—— ★ 这是一个**合法配置**，不是错误。 */
  public int queryCountOrDefault() {
    return queryCount == null ? DEFAULT_QUERY_COUNT : queryCount;
  }

  /** ★ 缺省 <strong>true</strong>：多意图问题本来就该被拆开，"默认不做"等于把这层功能关在配置里。 */
  public boolean decomposeEnabledOrDefault() {
    return decomposeEnabled == null || decomposeEnabled;
  }

  public int maxSubQuestionsOrDefault() {
    return maxSubQuestions == null ? DEFAULT_MAX_SUB_QUESTIONS : maxSubQuestions;
  }

  /**
   * ★ 缺省 <strong>false</strong>：多跳必然增加延迟与 token（多一次判定调用 + 多一轮检索）， 而 MVP 的 B4 是"首字延迟 ≤ 10s"（CPU 推理）⇒
   * 默认把这个成本留给想付的人（{@code 10 §3.4.2} 的原话）。
   */
  public boolean multiHopEnabledOrDefault() {
    return multiHopEnabled != null && multiHopEnabled;
  }

  public int maxHopsOrDefault() {
    return maxHops == null ? DEFAULT_MAX_HOPS : maxHops;
  }

  /**
   * 旧签名的构造器（{@code multiHopEnabled} 那一批，{@code #283}）。
   *
   * <p>★ 为什么要留：{@code rerankListwise} 是 {@code #151} 之后才有的第 12 格，而 {@code HitTestQuery} 被很多
   * 测试与调用点直接 {@code new} 出来（它们不关心 listwise）⇒ 不给这个重载就全部编译失败。缺省 {@code null} = 这次请求没指定，交给全局配置。
   */
  public HitTestQuery(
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
      Integer maxHops) {
    this(
        mode,
        threshold,
        topN,
        noRefStrategy,
        kbIds,
        question,
        queryCount,
        decomposeEnabled,
        maxSubQuestions,
        multiHopEnabled,
        maxHops,
        null,
        null);
  }

  /**
   * 旧签名的构造器（{@code rerankListwise} 那一批，{@code #151}）。
   *
   * <p>★ {@code diagnosticTopN}（{@code #344}）加进来时，{@code RetrievalService.specOf} 与 {@code
   * WorkflowSearchAdapter} 都是 12 参直接 {@code new} 出来的 —— 不给这个重载就全部编译失败。 缺省 {@code null} =
   * 这次请求没指定诊断口径。
   */
  public HitTestQuery(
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
      Boolean rerankListwise) {
    this(
        mode,
        threshold,
        topN,
        noRefStrategy,
        kbIds,
        question,
        queryCount,
        decomposeEnabled,
        maxSubQuestions,
        multiHopEnabled,
        maxHops,
        rerankListwise,
        null);
  }
}
