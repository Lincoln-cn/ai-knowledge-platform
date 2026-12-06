package cn.lincoln.aiplatform.toolkit.springai;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.UUID;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.agent.common.workspace.Workspace;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 按会话隔离的工作区。
 *
 * <p>★ 每个会话一个目录：社区的文件工具会按相对路径读写，不能共用 JVM 的当前目录 —— 那等于把 A 会话的文件 暴露给 B 会话。目录名用会话
 * id，工具内部无法通过参数跳出（FileSystemTools 还会做 real path 校验）。
 */
@Component
public class CommunityWorkspace {

  private static final Logger log = LoggerFactory.getLogger(CommunityWorkspace.class);

  private final Path root;

  public CommunityWorkspace(
      @Value("${app.toolkit.community.workspace-root:${java.io.tmpdir}/ai-platform/workspaces}")
          String root) {
    this.root = Paths.get(root).toAbsolutePath().normalize();
  }

  /** 当前这次调用的会话 id；没有请求上下文时返回固定占位 id。 */
  public UUID currentConversationId() {
    var request = InvocationScope.current();
    return request == null || request.conversationId() == null
        ? new UUID(0, 0)
        : request.conversationId();
  }

  /** 当前这次调用的会话目录；没有请求上下文时落到一个显式的占位目录，不悄悄用根目录。 */
  public Path currentPath() {
    return pathFor(currentConversationId());
  }

  public Path pathFor(UUID conversationId) {
    return ensure(root.resolve(conversationId.toString()));
  }

  public Workspace currentWorkspace() {
    return Workspace.local(currentPath());
  }

  /** 删掉超过保留期的会话目录；不跟随符号链接。 */
  public void cleanup(Duration retention) {
    if (!Files.isDirectory(root)) {
      return;
    }
    Instant cutoff = Instant.now().minus(retention);
    try (Stream<Path> children = Files.list(root)) {
      children
          .filter(Files::isDirectory)
          .filter(path -> !Files.isSymbolicLink(path))
          .filter(path -> modifiedBefore(path, cutoff))
          .forEach(this::deleteQuietly);
    } catch (IOException e) {
      log.warn("清理会话工作区失败：{}", e.getMessage());
    }
  }

  private Path ensure(Path path) {
    try {
      Files.createDirectories(path);
    } catch (IOException e) {
      throw new IllegalStateException("创建工作区失败：" + path, e);
    }
    return path;
  }

  private static boolean modifiedBefore(Path path, Instant cutoff) {
    try {
      return Files.getLastModifiedTime(path).toInstant().isBefore(cutoff);
    } catch (IOException e) {
      return false;
    }
  }

  private void deleteQuietly(Path directory) {
    try (Stream<Path> walk = Files.walk(directory)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException e) {
                  log.debug("删工作区文件失败：{} - {}", path, e.getMessage());
                }
              });
    } catch (IOException e) {
      log.warn("删工作区目录失败：{} - {}", directory, e.getMessage());
    }
  }
}
