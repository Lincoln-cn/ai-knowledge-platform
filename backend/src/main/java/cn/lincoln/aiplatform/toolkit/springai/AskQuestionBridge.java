package cn.lincoln.aiplatform.toolkit.springai;

import java.util.List;
import java.util.Map;

/**
 * 「向用户提问」的桥接口：工具侧只认这个形状，不依赖传输层。
 *
 * <p>放在 toolkit 是为了让 {@code SpringAiCommunityToolsConfiguration} 不必反向依赖 conversation； 实现放在
 * conversation 的 {@code AskQuestionService}。
 */
public interface AskQuestionBridge {

  Map<String, String> ask(List<Question> questions);

  record Question(String header, String question, boolean multiSelect, List<Option> options) {}

  record Option(String label, String description) {}
}
