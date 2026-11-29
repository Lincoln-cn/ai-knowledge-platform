package cn.lincoln.aiplatform.conversation.domain.stream;

import static cn.lincoln.aiplatform.conversation.domain.stream.StreamFixture.assembler;
import static cn.lincoln.aiplatform.conversation.domain.stream.StreamFixture.refs;
import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.platform.retrieval.SegmentRetrievalPort;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 检索分段耗时与引用<strong>同一帧</strong>到达。
 *
 * <p>★ 为什么这条值得单独一个测试：分段读数是"这批引用花了多久才来"，与 refs 是同一件事的两面。 若两者能各自到达，就可能出现"refs
 * 到了、读数没跟上"，前端会以为这次检索没花时间。
 *
 * <p>★ 三个分量各不相同：{@code refs} 必须有（空列表也是"检索跑完了"）、{@code notice} 可空、{@code stages} 空表示"没测过"。
 * 第三种最容易被归一成"零耗时"。
 */
class StreamAssemblerStagesTest {

  private static final List<SegmentRetrievalPort.Stage> STAGES =
      List.of(
          new SegmentRetrievalPort.Stage("查询理解", 0, 1),
          new SegmentRetrievalPort.Stage("全文检索", 428, 0),
          new SegmentRetrievalPort.Stage("重排", 7416, 8));

  @Test
  void stagesRideAlongWithTheReferencesFrame() {
    StreamAssembler asm = assembler();
    asm.begin();

    asm.references(refs(), null, STAGES);
    asm.delta("答话");
    asm.finish(StreamTerminationPath.COMPLETE, StreamFixture.DURATION_MS);

    StreamEvent.References emitted =
        asm.events().stream()
            .filter(StreamEvent.References.class::isInstance)
            .map(StreamEvent.References.class::cast)
            .findFirst()
            .orElseThrow();

    assertThat(emitted.stages()).hasSize(3);
    assertThat(emitted.stages().get(2).name()).isEqualTo("重排");
    assertThat(emitted.stages().get(2).ms()).isEqualTo(7416);
  }

  @Test
  void withoutStagesTheFrameCarriesAnEmptyList() {
    StreamAssembler asm = assembler();
    asm.begin();

    asm.references(refs(), null);
    asm.delta("答话");
    asm.finish(StreamTerminationPath.COMPLETE, StreamFixture.DURATION_MS);

    StreamEvent.References emitted =
        asm.events().stream()
            .filter(StreamEvent.References.class::isInstance)
            .map(StreamEvent.References.class::cast)
            .findFirst()
            .orElseThrow();

    assertThat(emitted.stages()).isEmpty();
  }

  @Test
  void aNullStagesIsTreatedAsNotMeasured() {
    StreamAssembler asm = assembler();
    asm.begin();

    asm.references(refs(), null, null);
    asm.delta("答话");
    asm.finish(StreamTerminationPath.COMPLETE, StreamFixture.DURATION_MS);

    StreamEvent.References emitted =
        asm.events().stream()
            .filter(StreamEvent.References.class::isInstance)
            .map(StreamEvent.References.class::cast)
            .findFirst()
            .orElseThrow();

    assertThat(emitted.stages()).isNotNull().isEmpty();
  }
}
