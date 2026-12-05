package cn.lincoln.aiplatform.retrieval.application;

import ai.djl.huggingface.tokenizers.Encoding;
import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import cn.lincoln.aiplatform.platform.onnx.OnnxModelAdminPort;
import cn.lincoln.aiplatform.platform.onnx.OnnxModelStatus;
import cn.lincoln.aiplatform.platform.retrieval.NoopRerankerAdapter;
import cn.lincoln.aiplatform.platform.retrieval.RerankPort;
import cn.lincoln.aiplatform.platform.retrieval.RerankProperties;
import cn.lincoln.aiplatform.platform.retrieval.RetrievalEngineSettingsStore;
import jakarta.annotation.PreDestroy;
import java.io.FileNotFoundException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * cross-encoder 重排实现（{@code BAAI/bge-reranker-base}，ONNX + DJL tokenizers）。
 *
 * <h3>★ 失败必须降级、绝不能让检索不可用</h3>
 *
 * <p>模型文件缺失 / 初始化失败 / 推理异常 ⇒ <b>返回原序</b>（显式委托 {@link NoopRerankerAdapter#INSTANCE}）+ {@code
 * log.warn} <b>同一个原因只打一次</b>（{@link RoutingEmbeddingAdapter} 的同款做法： 逐段调用会刷几十行，反而把真正的问题淹掉）。
 * 这与向量那一路"绝不静默回退 上游"（{@code LocalOnnxEmbedding}）的口径<b>相反</b>： 重排是增益件（坏了就退回 RRF
 * 原序，检索照样能用），向量是命脉件（换了向量空间就全错）。
 *
 * <h3>★ 懒加载与"一个 JVM 一个 OrtEnvironment"</h3>
 *
 * <p>照 {@code LocalOnnxEmbedding} 的实测结论：{@code OrtEnvironment} 是进程级单例（{@code getEnvironment()}
 * 全局一份， {@code close()} 是 no-op），<b>能卸载的只有 {@code OrtSession} 这一层</b> —— 所以 {@link PreDestroy} 只关
 * session 与 tokenizer， 不关 environment。 模型（约 1GB）在第一次调用时才加载：一次 {@code createSession}
 * 可能要数秒到数十秒，之后的调用只有推理耗时（离线实测 2.4s/条）。
 *
 * <h3>模型 IO（Python 端已验证）</h3>
 *
 * <ul>
 *   <li>输入 {@code input_ids} / {@code attention_mask}（int64 {@code [batch, seq]}）；{@code
 *       token_type_ids} <b>可选</b> —— 用 {@code session.getInputNames().contains(...)} 判定有没有再喂；
 *   <li>输出 logits {@code [batch, 1]}：取 {@code [:, 0]} 再 sigmoid 当分数；
 *   <li>{@code max_length} 512，{@code pad_id} 0 —— 批内按最长补齐（pad 补 0、mask 补 0），单次前向 {@code
 *       app.retrieval.rerank.forward-batch} 条（0 = 整个窗口一次算完）。
 * </ul>
 */
@Component
public class OnnxRerankerAdapter implements RerankPort, OnnxModelAdminPort {

  private static final Logger log = LoggerFactory.getLogger(OnnxRerankerAdapter.class);

  /** 在途重排数：手动释放要等它归零（见 {@link #release()}）。 */
  private final java.util.concurrent.atomic.AtomicInteger inFlight =
      new java.util.concurrent.atomic.AtomicInteger();

  /**
   * 单次前向的条数（{@code app.retrieval.rerank.forward-batch}；0 = 一次算完整个窗口）。
   *
   * <p>★ 这个数是<b>可调的</b>而不是常量：2026-11-14 之前写死 5（离线 Python 评测就是按 5 条一批量的）， 于是"窗口 10 =
   * 两次前向"。批大小同时影响两件事 —— 矩阵乘的摊薄与批内补齐的浪费 —— 而两者方向相反：
   * 批越大，算力摊得越薄（好），但按批内<b>最长</b>那条补齐的浪费也越多（坏）。哪个占上风只能实测， 所以它必须是配置项，不能是写死的直觉值。
   */
  private int batchSize(int window) {
    int configured =
        engineSettings == null
            ? properties.forwardBatch()
            : engineSettings.current().rerankForwardBatch();
    return configured <= 0 ? window : Math.min(configured, window);
  }

  /**
   * 运行参数（配置页可改）。可为 {@code null} —— 那些直接 {@code new OnnxRerankerAdapter(props)} 的测试不接库，走 yml 值。
   *
   * <p>★ 用 setter 注入而不是构造器第 2 参：这个类的构造器被 2 个测试类直接调用，且它只服务一个 "每批多少条"的旋钮 —— 为它改构造器签名会把无关的测试一起拖进来。
   */
  private RetrievalEngineSettingsStore engineSettings;

  @Autowired(required = false)
  public void setEngineSettings(RetrievalEngineSettingsStore engineSettings) {
    this.engineSettings = engineSettings;
  }

  /** 模型的最大输入长度（超过截断）：{@code bge-reranker-base} 是 512。 */
  /**
   * 截断上限的兜底值。
   *
   * <p>★ 2026-11-28 起真正生效的是 {@link RerankProperties#maxLength()}（每个实例可以不一样），
   * 这里只剩"配置里没给"时的兜底。留成常量而不是散落的字面量，是为了 grep 得到。
   */
  private static final int DEFAULT_MAX_LENGTH = 512;

  private static final String INPUT_IDS = "input_ids";
  private static final String ATTENTION_MASK = "attention_mask";
  private static final String TOKEN_TYPE_IDS = "token_type_ids";

  private final RerankProperties properties;

  /**
   * 单条候选截断的 token 数。
   *
   * <p>★ 兜底而不是抛：这个值只影响"算得快还是算得全"，取值非法时退化成历史行为 （512）比让整次检索失败要好 —— 但 {@link RerankProperties}
   * 的构造器已经拒了小于 32 的值， 走到兜底只可能是"没配"。
   */
  private int maxLength() {
    int configured =
        engineSettings == null
            ? properties.maxLength()
            : engineSettings.current().rerankMaxLength();
    return configured >= 32 ? configured : DEFAULT_MAX_LENGTH;
  }

  /** 已警告过的原因键（同一个原因只打一次 warn，见类注释）。 */
  private final Set<String> warnedReasons = ConcurrentHashMap.newKeySet();

  /** 懒加载的推理组件（null = 未加载）；初始化失败记进 {@link #loadFailure}。 */
  private final AtomicReference<Bundle> bundle = new AtomicReference<>();

  private final AtomicReference<String> loadFailure = new AtomicReference<>();

  /**
   * 一次加载好的推理组件。
   *
   * <p>★ {@code maxLength} 记在这里是有用的：tokenizer 的截断长度在构造时就固定了 （{@code
   * optMaxLength}），而它是<b>懒加载后缓存</b>的 —— 配置页把长度从 512 改成 256 之后， 若不复用旧 bundle 就会一直按 512
   * 跑，页面上改了、实际没变，而且没有任何提示。
   */
  private record Bundle(
      OrtEnvironment environment,
      OrtSession session,
      HuggingFaceTokenizer tokenizer,
      boolean needsTokenTypeIds,
      int maxLength,
      java.nio.file.Path tokenizerPath) {}

  public OnnxRerankerAdapter(RerankProperties properties) {
    this.properties = properties;
  }

  /**
   * 重排前 {@code topK} 个候选（契约见 {@link RerankPort}）；任何失败返回原序。
   *
   * @param query 原始问题
   * @param candidateIds 候选（已按融合分数排好）
   * @param texts segmentId → 正文（缺项按空串）
   * @param topK 重排窗口
   * @return 重排后的排列；失败 = 原序
   */
  @Override
  public List<UUID> rerank(
      String query, List<UUID> candidateIds, Map<UUID, String> texts, int topK) {
    if (candidateIds == null || candidateIds.size() < 2 || topK < 2) {
      // 一条或零条没什么可排的（含 topK=1 的退化配置）：直接原序，连模型都不用碰
      return candidateIds;
    }
    int window = Math.min(topK, candidateIds.size());
    List<UUID> head = new ArrayList<>(candidateIds.subList(0, window));
    inFlight.incrementAndGet();
    try {
      Bundle ready = requireBundle();
      double[] scores = score(ready, query, head, texts);
      // ★ 稳定排序：同分保持原序（Arrays.sort(T[], Comparator) 是稳定排序）
      Integer[] order = new Integer[window];
      for (int i = 0; i < window; i++) {
        order[i] = i;
      }
      Arrays.sort(order, (a, b) -> Double.compare(scores[b], scores[a]));
      List<UUID> result = new ArrayList<>(candidateIds.size());
      for (int idx : order) {
        result.add(head.get(idx));
      }
      // 窗口外保持原序（重排只决定"谁进答案"，不淘汰任何候选）
      result.addAll(candidateIds.subList(window, candidateIds.size()));
      return result;
    } catch (Exception failure) {
      warnOnce(
          "inference:" + failure.getClass().getSimpleName(),
          "cross-encoder 重排失败，本次降级返回原序（同一原因不再重复告警）：{}",
          failure);
      return NoopRerankerAdapter.INSTANCE.rerank(query, candidateIds, texts, topK);
    } finally {
      inFlight.decrementAndGet();
    }
  }

  /** 按给定截断长度建 tokenizer（首次加载与「配置改短后重建」共用这一处）。 */
  private static HuggingFaceTokenizer tokenizerOf(java.nio.file.Path path, int maxLength)
      throws java.io.IOException {
    return HuggingFaceTokenizer.builder()
        .optTokenizerPath(path)
        .optMaxLength(maxLength)
        .optTruncation(true)
        .optAddSpecialTokens(true)
        .optPadding(false)
        .build();
  }

  /**
   * 尽力释放旧 tokenizer。
   *
   * <p>★ 吞掉异常而不是让重建失败：DJL 的 tokenizer 是否实现 {@code AutoCloseable} 取决于版本， 而「释放不了」只是少还一点 JNI
   * 句柄（配置变更频率极低，重启即全释放）， 让它把一次正常检索打成失败就不值了。
   */
  private static void suppress(Object tokenizer) {
    if (tokenizer instanceof AutoCloseable closeable) {
      try {
        closeable.close();
      } catch (Exception ignored) {
        // 见 javadoc：尽力而为
      }
    }
  }

  /** 懒加载：第一次调用时才建 {@code OrtSession}；失败缓存下来（重启才重试）。 */
  private Bundle requireBundle() throws Exception {
    int wanted = maxLength();
    Bundle ready = bundle.get();
    if (ready != null && ready.maxLength() == wanted) {
      return ready;
    }
    synchronized (this) {
      ready = bundle.get();
      if (ready != null && ready.maxLength() == wanted) {
        return ready;
      }
      if (ready != null) {
        // ★ 只重建 tokenizer：截断长度与 OrtSession 无关，重载 275MB 的模型没必要。
        HuggingFaceTokenizer rebuilt = tokenizerOf(ready.tokenizerPath(), wanted);
        suppress(ready.tokenizer());
        Bundle swapped =
            new Bundle(
                ready.environment(),
                ready.session(),
                rebuilt,
                ready.needsTokenTypeIds(),
                wanted,
                ready.tokenizerPath());
        bundle.set(swapped);
        log.info("重排截断长度改为 {} 个 token，tokenizer 已重建（模型未重载）", wanted);
        return swapped;
      }
      String failure = loadFailure.get();
      if (failure != null) {
        throw new IllegalStateException(failure);
      }
      try {
        Path model = resolve(properties.modelPath());
        Path tokenizerPath = resolve(properties.tokenizerPath());
        if (!Files.isRegularFile(model)) {
          throw new FileNotFoundException("重排模型文件不存在：" + model);
        }
        if (!Files.isRegularFile(tokenizerPath)) {
          throw new FileNotFoundException("重排 tokenizer 文件不存在：" + tokenizerPath);
        }
        // ★ 一个 JVM 只有一个 OrtEnvironment（getEnvironment() 全局一份）；能卸载的只有 OrtSession 这一层
        OrtEnvironment environment = OrtEnvironment.getEnvironment();
        boolean needsTokenTypeIds;
        OrtSession session;
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        try {
          // ★ 线程数必须显式设：默认值在 Windows 上表现为单线程，而离线 Python 评测用的是全核
          //   （同一批候选、同一条 query 前 5 段：Python 2.6s vs 真栈 13.1s，差 5 倍就出在这里）。
          int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
          options.setIntraOpNumThreads(cores);
          options.setInterOpNumThreads(1);
          options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
          session = environment.createSession(model.toString(), options);
        } finally {
          options.close();
        }
        needsTokenTypeIds = session.getInputNames().contains(TOKEN_TYPE_IDS);
        HuggingFaceTokenizer tokenizer = tokenizerOf(tokenizerPath, wanted);
        Bundle loaded =
            new Bundle(environment, session, tokenizer, needsTokenTypeIds, wanted, tokenizerPath);
        bundle.set(loaded);
        log.info(
            "cross-encoder 重排已加载：{}（token_type_ids={}，窗口 topK={}）",
            model,
            needsTokenTypeIds,
            properties.topK());
        return loaded;
      } catch (Exception initFailure) {
        String reason =
            "重排模型加载失败（app.retrieval.rerank.model-path={}）：{}"
                .formatted(properties.modelPath(), initFailure.getMessage());
        loadFailure.set(reason);
        warnOnce(
            "load:" + initFailure.getClass().getSimpleName(),
            "cross-encoder 重排加载失败，本次起降级返回原序（同一原因不再重复告警）：{}",
            initFailure);
        throw new IllegalStateException(reason, initFailure);
      }
    }
  }

  /** 按 {@link #batchSize(int)} 条一批算分。 */
  private double[] score(Bundle ready, String query, List<UUID> head, Map<UUID, String> texts)
      throws Exception {
    double[] all = new double[head.size()];
    int batch = batchSize(head.size());
    for (int from = 0; from < head.size(); from += batch) {
      int to = Math.min(from + batch, head.size());
      double[] chunk = forward(ready, query, head, texts, from, to);
      System.arraycopy(chunk, 0, all, from, chunk.length);
    }
    return all;
  }

  /** 一次前向：批内按最长补齐（pad 补 0、mask 补 0），输出 logits [batch,1] 取 [:,0] 再 sigmoid。 */
  private double[] forward(
      Bundle ready, String query, List<UUID> head, Map<UUID, String> texts, int from, int to)
      throws Exception {
    int size = to - from;
    long[][] inputIds = new long[size][];
    long[][] attentionMask = new long[size][];
    long[][] tokenTypeIds = ready.needsTokenTypeIds() ? new long[size][] : null;
    int seqLen = 0;
    for (int i = 0; i < size; i++) {
      String passage = texts.getOrDefault(head.get(from + i), "");
      Encoding encoded = ready.tokenizer().encode(query, passage);
      long[] ids = clamp(encoded.getIds());
      long[] mask = clamp(encoded.getAttentionMask());
      long[] types = clamp(encoded.getTypeIds());
      inputIds[i] = ids;
      attentionMask[i] = mask;
      if (tokenTypeIds != null) {
        tokenTypeIds[i] = types;
      }
      seqLen = Math.max(seqLen, ids.length);
    }
    // pad 到批内最长（pad_id = 0，mask = 0 —— 对应 tokenizer 的 [PAD]）
    inputIds = pad(inputIds, seqLen);
    attentionMask = pad(attentionMask, seqLen);
    if (tokenTypeIds != null) {
      tokenTypeIds = pad(tokenTypeIds, seqLen);
    }

    double[] scores = new double[size];
    try (OnnxTensor idsTensor = OnnxTensor.createTensor(ready.environment(), inputIds);
        OnnxTensor maskTensor = OnnxTensor.createTensor(ready.environment(), attentionMask)) {
      Map<String, OnnxTensor> inputs = new LinkedHashMap<>();
      inputs.put(INPUT_IDS, idsTensor);
      inputs.put(ATTENTION_MASK, maskTensor);
      try (OnnxTensor typesTensor =
          tokenTypeIds == null
              ? null
              : OnnxTensor.createTensor(ready.environment(), tokenTypeIds)) {
        if (typesTensor != null) {
          inputs.put(TOKEN_TYPE_IDS, typesTensor);
        }
        try (OrtSession.Result result = ready.session().run(inputs)) {
          float[][] logits = (float[][]) result.get(0).getValue();
          for (int i = 0; i < size; i++) {
            scores[i] = 1.0 / (1.0 + Math.exp(-logits[i][0]));
          }
        }
      }
    }
    return scores;
  }

  /**
   * 防御性截断：tokenizer 已按 {@link #maxLength()} 截断，这里再兜一层（导出形状不同也不至于炸）。
   *
   * <p>★ 非 static：截断上限现在是每个实例的配置（{@code app.retrieval.rerank.max-length}）， 静态方法读不到它。
   */
  private long[] clamp(long[] values) {
    int maxLength = maxLength();
    return values.length > maxLength ? Arrays.copyOf(values, maxLength) : values;
  }

  /** 批内补齐到 {@code seqLen}：补 0（pad_id = 0）。 */
  private static long[][] pad(long[][] batch, int seqLen) {
    for (int i = 0; i < batch.length; i++) {
      if (batch[i].length < seqLen) {
        batch[i] = Arrays.copyOf(batch[i], seqLen);
      }
    }
    return batch;
  }

  /**
   * 相对路径按"当前工作目录 → 上一层"解析（照 {@code LocalOnnxEmbedding#resolve}）： 跑在 {@code
   * backend/}（surefire）或仓库根（IDE）都能找到 {@code models/}。
   */
  private static Path resolve(String configured) {
    Path path = Path.of(configured);
    if (path.isAbsolute() || Files.isRegularFile(path)) {
      return path;
    }
    Path parent = Path.of("").toAbsolutePath().getParent();
    Path fallback = parent == null ? null : parent.resolve(configured);
    return fallback != null && Files.isRegularFile(fallback) ? fallback : path;
  }

  /** 同一个原因只打一次 warn（逐段调用会刷几十行，反而把真正的问题淹掉）。 */
  private void warnOnce(String reasonKey, String message, Exception failure) {
    if (!warnedReasons.add(reasonKey)) {
      return;
    }
    log.warn(message, failure.getMessage(), failure);
  }

  /**
   * 读状态：不触发加载。
   *
   * <p>★ 体积写的是模型文件大小（275MB 档），不是内存占用 —— 进程 RSS 在 JVM 内读不到，界面只给"加载/未加载"与文件大小。
   */
  @Override
  public OnnxModelStatus status() {
    boolean loaded = bundle.get() != null;
    return new OnnxModelStatus(
        "rerank",
        "重排（bge-reranker-base）",
        loaded,
        true,
        "模型文件约 275MB；第一次检索且启用重排时加载，可手动释放（释放后首次检索会重新加载）");
  }

  /**
   * 手动释放：先等在途推理结束再关会话（同 {@code OnnxNerRecognizer#release()} 的理由 —— 关掉别的线程正在用的 OrtSession 会让
   * onnxruntime 访问已释放内存）。
   */
  @Override
  public boolean release() {
    long deadline = System.nanoTime() + 5_000_000_000L;
    while (inFlight.get() > 0 && System.nanoTime() < deadline) {
      java.util.concurrent.locks.LockSupport.parkNanos(20_000_000L);
    }
    if (inFlight.get() > 0) {
      log.warn("重排仍有 {} 次推理在途，跳过释放（避免关闭会话导致 native 崩溃）", inFlight.get());
      return false;
    }
    boolean loaded = bundle.get() != null;
    shutdown();
    return loaded;
  }

  /** 只关 {@code OrtSession} 与 tokenizer —— {@code OrtEnvironment} 是进程级单例，不关（见类注释）。 */
  @PreDestroy
  void shutdown() {
    Bundle ready = bundle.getAndSet(null);
    if (ready == null) {
      return;
    }
    try {
      ready.session().close();
    } catch (Exception failure) {
      log.warn("关闭重排 OrtSession 失败（忽略）：{}", failure.getMessage());
    }
    try {
      ready.tokenizer().close();
    } catch (Exception failure) {
      log.warn("关闭重排 tokenizer 失败（忽略）：{}", failure.getMessage());
    }
  }

  /** 测试钩子：诊断用，返回是否已加载（不触发加载）。 */
  boolean loadedForTest() {
    return bundle.get() != null;
  }

  /** 测试钩子：诊断用，返回是否已加载失败（不触发加载）。 */
  String loadFailureForTest() {
    return loadFailure.get();
  }
}
