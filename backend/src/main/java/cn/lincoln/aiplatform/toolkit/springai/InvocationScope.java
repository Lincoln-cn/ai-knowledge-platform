package cn.lincoln.aiplatform.toolkit.springai;

import cn.lincoln.aiplatform.toolkit.InvocationRequest;

/**
 * 当前这次社区工具调用所属的请求。
 *
 * <p>★ 社区工具对象是在 {@code invoke} 里新建的，构造时拿不到会话 id；适配器在调用前后用这个 ThreadLocal
 * 把请求借给工具工厂，工具工厂再用它决定工作区。调用结束必须清理，避免线程复用时串会话。
 */
public final class InvocationScope {

  private static final ThreadLocal<InvocationRequest> CURRENT = new ThreadLocal<>();

  private InvocationScope() {}

  public static void set(InvocationRequest request) {
    CURRENT.set(request);
  }

  public static InvocationRequest current() {
    return CURRENT.get();
  }

  public static void clear() {
    CURRENT.remove();
  }
}
