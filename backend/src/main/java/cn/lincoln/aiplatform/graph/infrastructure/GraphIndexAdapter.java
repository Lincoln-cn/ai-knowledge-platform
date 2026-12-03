package cn.lincoln.aiplatform.graph.infrastructure;

import cn.lincoln.aiplatform.graph.application.EntityExtractionService;
import cn.lincoln.aiplatform.platform.graph.GraphIndexPort;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@link GraphIndexPort} 的 graph 侧实现：转调 {@link EntityExtractionService}。
 *
 * <p>★ 只做类型换乘（端口的 Segment → 抽取服务的 Segment），不加业务逻辑 —— 抽取的取舍（NER / 规则 / LLM 补抽）归 graph
 * 自己，端口只回答"谁在什么时候叫它"。
 *
 * <p>★ 不阻塞调用方：入库路径只负责"通知"，抽取走 {@code extractAndStoreAsync} 自己的线程池执行； 失败只记日志（文档可用性不受影响，这条语义由抽取服务保证）。
 */
@Component
class GraphIndexAdapter implements GraphIndexPort {

  private static final Logger log = LoggerFactory.getLogger(GraphIndexAdapter.class);

  private final EntityExtractionService extraction;

  GraphIndexAdapter(EntityExtractionService extraction) {
    this.extraction = extraction;
  }

  @Override
  public void extract(UUID kbId, UUID documentId, List<Segment> segments) {
    List<EntityExtractionService.Segment> converted =
        segments.stream()
            .map(s -> new EntityExtractionService.Segment(s.id(), s.content()))
            .toList();
    extraction
        .extractAndStoreAsync(kbId, documentId, converted)
        .whenComplete(
            (inserted, error) -> {
              if (error != null) {
                log.warn("#实体抽取 异步任务异常（文档 {}）：{}", documentId, error.toString());
              }
            });
  }
}
