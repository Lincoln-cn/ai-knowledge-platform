package cn.lincoln.aiplatform.conversation.web;

import cn.lincoln.aiplatform.conversation.application.AskQuestionService;
import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** 回答模型在对话中途提出的问题（SSE {@code question} 事件的回执通道）。 */
@RestController
@RequestMapping("/api/v1/conversations")
public class QuestionController {

  private final AskQuestionService questions;

  public QuestionController(AskQuestionService questions) {
    this.questions = questions;
  }

  @PostMapping("/{conversationId}/questions/{questionId}")
  @PreAuthorize("isAuthenticated()")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void answer(
      @PathVariable UUID conversationId,
      @PathVariable UUID questionId,
      @RequestBody AnswerBody body) {
    boolean accepted =
        questions.answer(conversationId, questionId, body == null ? null : body.answers());
    if (!accepted) {
      throw new BusinessException(ErrorCode.CONFLICT, "这个问题已经结束或不属于这条会话", "如果页面还停在问题卡片上，刷新后继续");
    }
  }

  /** 答案按 `question` 原文做键（与工具侧 validateAnswers 的口径一致）。 */
  public record AnswerBody(Map<String, String> answers) {}
}
