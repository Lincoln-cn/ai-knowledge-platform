package cn.lincoln.aiplatform.caliber;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaField;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「口径组」六条断言共用的<strong>形状读数</strong>（第 16 周并行轨，issue {@code #81}–{@code #88}）。
 *
 * <h3>为什么这六个断言要有两个独立的见证人</h3>
 *
 * <p>口径组钉的是「<strong>当前没做这件事</strong>」。这类断言最容易写成<strong>恒绿</strong>—— 例如"扫一遍源码里有没有 {@code pii}
 * 这个词"，只要没人把字段起名叫 {@code pii} 就永远绿，与被测行为无关。 所以本类只提供两种**可逐字核对**的读数：
 *
 * <ol>
 *   <li>{@link #instanceFields} —— 实体类上<strong>真正声明的字段</strong>（名字 + 类型）， 由 ArchUnit 从 {@code
 *       target/classes} 的字节码里读，<strong>不读源码文本</strong>（源码里的注释提到某个名字不算数）；
 *   <li>{@link #tableColumns} —— <strong>迁移文件里真正建出来的列</strong>， 从 {@code classpath:db/migration/**}
 *       读（不依赖工作目录，本地与 CI 走同一份资源）。
 * </ol>
 *
 * <p>两者合起来才叫"位置是空的"：实体加了字段而迁移没加（或反之）都会被其中一条抓住， 而"顺手在某处加一列"正是本项目最贵的那类改动（{@code 13
 * §8.2}：会改数据形状的东西必须第一次就做对）。
 *
 * <h3>★ 为什么断言写成"全量列清单相等"而不是"不含某个名字"</h3>
 *
 * <p>「不含 X」这种断言在别人把 X 改名成 Y 之后<strong>照样绿</strong>，而缺口的实质没变。
 * 全量清单相等则相反：<strong>任何</strong>增量都会让它变红，逼人回来读这条断言在守什么。 这是刻意的摩擦 —— 口径组的全部价值就是"别把没做的事读成已经做了"。
 *
 * <p>★ 本类<strong>不需要库、不需要 Spring</strong>：两个读数都是纯读字节码与纯读资源文本， 所以它在没装 Docker 的本机与 CI 上跑出的是同一份结论。
 */
final class CaliberShape {

  /** 迁移文件的 classpath 根（{@code backend/src/main/resources/db/migration}）。 */
  private static final String MIGRATION_ROOT = "db/migration";

  /**
   * 迁移文件的相对路径（相对 {@link #MIGRATION_ROOT}）。
   *
   * <p>★★ <strong>这份清单必须"跑完全部迁移"逐字齐全</strong> —— 它的每一处遗漏都会让 {@link #tableColumns} 与 {@link
   * #migrationText()} <strong>静默少读一段</strong>，而那两条断言写的是"全量清单相等"：
   * 少读的那一段会让基线<strong>看起来是对的</strong>（两侧同时变旧）。{@code V34} 就是这么被发现的 —— 它给 {@code kb_document}
   * 加了四列，而本清单停在 {@code V30}，于是"列清单"那条断言在 实体字段那条已经红了的情况下<strong>照样绿</strong>（假绿）。
   *
   * <p>★ 判据：<strong>新增任何迁移文件时，这里必须同步</strong>；一个新增的迁移若在这份清单之外， 它建出来的形状对所有口径断言<strong>不存在</strong>。
   */
  private static final List<String> MIGRATION_FILES =
      List.of(
          "platform/V1__platform_baseline.sql",
          "platform/V2__platform_event_publication.sql",
          "platform/V9__platform_enum_machine_codes.sql",
          "platform/V24__platform_dictionary.sql",
          "platform/V26__platform_kb_category_unify.sql",
          // ★★ 2026-10-31（#267）：下面 27 个文件曾长期漏登，本清单停在 V34 那一批。
          //   漏登的后果不是"少一行记录"，而是 tableColumns() / migrationText() 对它们静默少读一段；
          //   而两条断言写的是"全量清单相等" ⇒ 两侧同时变旧、断言照样绿（V34 当年正是这样被发现的）。
          //   ★ 现在由 MigrationInventoryTest 把这份清单与源码树逐个比对，漏登当场变红。
          "platform/V59__platform_quota_seams.sql",
          "platform/V56__platform_audit_log.sql",
          "platform/V58__platform_audit_retention.sql",
          "platform/V83__platform_compliance_baseline.sql",
          "platform/V84__platform_agreement_consent.sql",
          "platform/V85__platform_algorithm_filing_slots.sql",
          "platform/V100__platform_retrieval_engine_settings.sql",
          // ★ V103 不是 V102：V102 已被 conversation/V102__conversation_memory_convention.sql 用掉。
          //   迁移版本号是全局命名空间、不按目录（`ROADMAP §11.10.70`：曾出现过两个 V54）。
          "platform/V103__platform_guard_settings.sql",
          "platform/V104__platform_login_log.sql",
          "platform/V105__platform_complaint_event.sql",
          "identity/V3__identity_auth.sql",
          "identity/V4__identity_seed_demo_accounts.sql",
          "identity/V5__identity_login_lockout.sql",
          "identity/V6__identity_role_scope_and_permissions.sql",
          "identity/V7__identity_permission_source_of_truth_comment.sql",
          "identity/V10__identity_enum_machine_codes.sql",
          "identity/V25__identity_organization.sql",
          "identity/V28__identity_user_org_seed.sql",
          "modelcatalog/V8__modelcatalog_ai_model.sql",
          "modelcatalog/V11__modelcatalog_enum_machine_codes.sql",
          "modelcatalog/V37__modelcatalog_embedding_max_chars.sql",
          "modelcatalog/V38__modelcatalog_e5_max_chars.sql",
          "modelcatalog/V45__modelcatalog_model_provider.sql",
          "modelcatalog/V46__modelcatalog_model_provider_id.sql",
          "modelcatalog/V98__modelcatalog_media_kinds.sql",
          "knowledge/V12__knowledge_knowledge_base.sql",
          "knowledge/V13__knowledge_document.sql",
          "knowledge/V14__knowledge_document_parsed_content.sql",
          "knowledge/V15__knowledge_segment.sql",
          "knowledge/V16__knowledge_vec_embedding.sql",
          "knowledge/V17__knowledge_segment_title_length.sql",
          "knowledge/V18__knowledge_document_ocr_progress.sql",
          "knowledge/V19__knowledge_segment_content_tsv.sql",
          "knowledge/V20__knowledge_base_retrieval_params.sql",
          "knowledge/V21__knowledge_document_classification_rank.sql",
          "knowledge/V22__knowledge_segment_classification.sql",
          "knowledge/V23__knowledge_base_query_understanding.sql",
          "knowledge/V27__knowledge_document_org.sql",
          "knowledge/V31__knowledge_qa_pair.sql",
          "knowledge/V34__knowledge_document_scope.sql",
          "knowledge/V54__knowledge_base_drop_count_columns.sql",
          "knowledge/V55__knowledge_document_revision_seam.sql",
          "knowledge/V57__knowledge_label_seam.sql",
          "knowledge/V65__knowledge_base_retrieval_multi_hop.sql",
          "knowledge/V70__knowledge_document_parse_expected_at.sql",
          "knowledge/V80__knowledge_document_attachment_id.sql",
          "knowledge/V92__kb_entity.sql",
          "knowledge/V94__kb_entity_merge.sql",
          "knowledge/V95__kb_entity_mention.sql",
          "knowledge/V96__kb_relation.sql",
          "knowledge/V93__kb_entity_dict.sql",
          "assistant/V29__assistant_app.sql",
          "assistant/V30__assistant_access_credential.sql",
          "assistant/V47__assistant_prompt_catalog.sql",
          "assistant/V48__assistant_prompt_type_seed.sql",
          "assistant/V50__assistant_favorite.sql",
          "assistant/V51__assistant_grant.sql",
          "assistant/V52__assistant_api_key.sql",
          "assistant/V60__assistant_workflow_draft.sql",
          "assistant/V61__assistant_workflow_version.sql",
          "assistant/V62__assistant_workflow_record.sql",
          "assistant/V66__assistant_retrieval_multi_hop.sql",
          "assistant/V67__assistant_retrieval_query_count_check.sql",
          "assistant/V68__assistant_model_id_dangling_cleanup.sql",
          "assistant/V69__assistant_workflow_node_execution.sql",
          "assistant/V86__assistant_retrieval_rerank_listwise.sql",
          "conversation/V32__conversation.sql",
          "conversation/V33__conversation_message.sql",
          "conversation/V35__conversation_message_feedback.sql",
          "conversation/V36__conversation_feedback.sql",
          "conversation/V39__conversation_chat_settings.sql",
          "conversation/V40__conversation_chat_settings_system_prompt.sql",
          "conversation/V41__conversation_chat_settings_retrieval.sql",
          "conversation/V42__conversation_chat_settings_history.sql",
          "conversation/V43__conversation_chat_settings_suggestion_count.sql",
          "conversation/V44__conversation_chat_settings_suggestion_enabled.sql",
          "conversation/V49__message_feedback_state.sql",
          "conversation/V53__conversation_share.sql",
          "conversation/V63__conversation_file.sql",
          "conversation/V87__conversation_message_prologue.sql",
          "conversation/V101__conversation_memory.sql",
          "conversation/V102__conversation_memory_convention.sql",
          "assistant/V88__assistant_trigger_slots.sql",
          "assistant/V89__assistant_template_center.sql",
          "assistant/V90__assistant_template_builtin_seed.sql",
          "assistant/V91__assistant_workflow_record_user.sql",
          "assistant/V97__assistant_workflow_pause.sql",
          "assistant/V99__assistant_trigger_schedule.sql",
          // ★★ 2026-11-19/20 批（V106–V114）：清单此前停在 V105，本批新增的九个迁移漏登，
          //   MigrationInventoryTest 当场红 —— `#267` 的教训（漏登 ⇒ 对所有口径断言不存在）又长回来了。
          //   新增迁移时同步这里，删迁移时也要同步（两侧都咬）。
          "assistant/V106__assistant_prompt_config_seed.sql",
          "assistant/V107__assistant_template_seed_more.sql",
          "assistant/V108__assistant_prompt_config_kind.sql",
          "assistant/V109__assistant_question_template_seed.sql",
          "conversation/V110__conversation_chat_settings_prologue.sql",
          "assistant/V111__assistant_template_multi_turn_shape.sql",
          "assistant/V112__as_prompt_config_version.sql",
          "conversation/V113__message_first_token_ms.sql",
          "assistant/V114__as_prompt_eval.sql",
          // 0.9.7 第 1 层断言：两列 JSON（题目侧定义、答案侧判定快照）
          "assistant/V115__as_prompt_eval_assertions.sql",
          // 0.9.8：更正 gr_relation 的表注释（V96 那句「检索链路今天不消费它」已过时）。
          // ★ 为什么是单独一条迁移：已应用的迁移文件不可修改（改注释也会让 Flyway 校验和失配，
          //   后端直接起不来，2026-11-27 实测），所以更正说明只能新增一条 comment 迁移。
          "knowledge/V116__kb_relation_comment.sql",
          // 0.9.8 可调参数声明（ai_model.param_schema）
          "modelcatalog/V117__modelcatalog_param_schema.sql",
          // 0.9.9 受控关系从四类扩到七类
          "knowledge/V118__kb_relation_more_types.sql",
          // 0.9.9 问答对接进检索：直答开关 + 问句分词索引（#78）
          "knowledge/V119__kb_qa_pair_direct_answer.sql",
          // 0.9.9 重排截断长度进配置页（可运行时改）
          "platform/V120__platform_retrieval_max_length.sql",
          "knowledge/V121__kb_entity_mission_type.sql",
          "knowledge/V122__kb_extraction_run.sql",
          "knowledge/V123__kb_entity_anchor_allowed.sql",
          "knowledge/V124__kb_entity_dict_person_kinds.sql",
          "knowledge/V125__kb_entity_review_state.sql",
          // ── 以下为 S5–0.12 期间新增、此前漏登记的迁移（2026-12-03 补，MigrationInventoryTest 报红）──
          "assistant/V132__agent_type.sql",
          "conversation/V127__cv_message_retrieval_stages.sql",
          "conversation/V128__conversation_chat_settings_retrieval_mode.sql",
          "conversation/V129__feedback_event.sql",
          "conversation/V137__share_shared_with.sql",
          "conversation/V158__cv_request_trace.sql",
          "toolkit/V130__tool_execution.sql",
          "toolkit/V131__tool_binding.sql",
          "toolkit/V133__agent_task.sql",
          "toolkit/V134__agent_task_resume.sql",
          "toolkit/V135__agent_task_tool_calls.sql",
          "toolkit/V136__artifact_storage_key.sql",
          "toolkit/V138__agent_task_tokens.sql",
          "knowledge/V126__kb_entity_merge_dismiss.sql",
          "graph/V139__graph_module.sql",
          // ── 0.13.2 工具库批（2026-12-05）：V151 加包与包内项，V152 加提示词侧工具绑定。
          //   两条都漏登过一次 —— 加迁移必须同步这里（MigrationInventoryTest 两侧都咬）。
          "toolkit/V151__tool_bundle.sql",
          "toolkit/V152__prompt_tool_binding.sql",
          // ── 0.14.0 A3（2026-12-05）：应用级任务预算三格。
          "assistant/V153__assistant_agent_budget.sql",
          "assistant/V157__assistant_agent_total_timeout.sql",
          // ── 0.15.0 A5（2026-12-06）：社区工具集登记。
          "toolkit/V154__community_tools.sql",
          "toolkit/V155__task_tools.sql",
          "toolkit/V156__ask_question_tool.sql",
          // ── 0.19.0 C3（2026-12-10）：函数库（用户脚本作为工具）。
          "toolkit/V159__function_library.sql",
          // ── 0.19.1 C（2026-12-10）：真实对话里的编排执行归属。
          "conversation/V160__workflow_conversation.sql",
          "assistant/V161__assistant_call_count.sql",
          "toolkit/V162__tool_permission.sql");

  private CaliberShape() {}

  // ────────────────────────── 读数①：实体的字段形状 ──────────────────────────

  /**
   * 实体类上<strong>真正声明的实例字段</strong>：{@code "字段名: 类型简单名"}。
   *
   * <p>★ 排除 {@code static} 与编译器合成字段（如内部类的 {@code this$0}）：它们与"这条记录存了什么"无关， 把它们算进来会让"加一个常量"也把断言弄红 ——
   * 那样红的理由就不可读了。
   *
   * <p>★ 类型取简单名：断言消息要能一眼读懂形状变化，全限定名在 diff 里没人看得下去。
   */
  static List<String> instanceFields(JavaClass type) {
    List<String> fields = new ArrayList<>();
    for (JavaField field : type.getFields()) {
      if (field.getModifiers().contains(JavaModifier.STATIC)
          || field.getModifiers().contains(JavaModifier.SYNTHETIC)) {
        continue;
      }
      fields.add(field.getName() + ": " + field.getRawType().getSimpleName());
    }
    return fields;
  }

  /**
   * 一个类的<strong>公开方法签名</strong>：{@code "方法名(参数类型简单名, …)"}。
   *
   * <p>用途：断言"某个能力今天压根没有入口"。它比"找一个叫 sync 的方法"强的地方在于 ——
   * 断言的是<strong>整张入口表</strong>，改个名字不会让它变绿，而任何新增入口都会让它变红。
   *
   * <p>★ 参数类型只取简单名（{@code UUID} 而不是全限定名）：断言消息要能读。 ★ 这里<strong>不</strong>数参数个数：个数的读数在 diff
   * 里看不出"换了个类型"，而类型正是这条断言要看的东西。
   */
  static List<String> publicSignatures(JavaClass type) {
    List<String> signatures = new ArrayList<>();
    for (JavaMethod method : type.getMethods()) {
      if (!method.getModifiers().contains(JavaModifier.PUBLIC)
          || method.getName().startsWith("$")) {
        continue;
      }
      StringBuilder params = new StringBuilder();
      for (JavaClass parameter : method.getRawParameterTypes()) {
        if (params.length() > 0) {
          params.append(", ");
        }
        params.append(parameter.getSimpleName());
      }
      signatures.add(method.getName() + "(" + params + ")");
    }
    return signatures;
  }

  // ────────────────────────── 读数②：迁移文件建出来的列 ──────────────────────────

  /**
   * 该表在<strong>全部迁移跑完之后</strong>的列清单（顺序 = 定义顺序）。
   *
   * <p>认得四种写法：{@code create table ... ( ... )} 里的列、{@code alter table ... add column ...}、 {@code
   * alter table ... rename column a to b}、{@code alter table ... drop column x}。★ 后三种必须认，否则这个形状是
   * V25 加的、 V54 删的这类增量会读不出来。
   *
   * @param table 表名（小写）
   */
  static List<String> tableColumns(String table) {
    Map<String, LinkedHashSet<String>> tables = new LinkedHashMap<>();
    for (String file : MIGRATION_FILES) {
      applyMigrations(stripComments(read(file)), tables);
    }
    return List.copyOf(tables.getOrDefault(table, new LinkedHashSet<>()));
  }

  /**
   * 迁移文件里的<strong>标识符</strong>（去掉注释后的原文）。
   *
   * <p>用途：断言"某个名字在整个迁移目录里一次都没出现过"。 它比列清单更弱（会被注释与无关表命中），所以只用在"这个名字压根不该存在"这类否定断言上， 与 {@link
   * #tableColumns} 一起构成两条互补的读数。
   */
  static String migrationText() {
    StringBuilder all = new StringBuilder();
    for (String file : MIGRATION_FILES) {
      all.append(stripComments(read(file))).append('\n');
    }
    return all.toString();
  }

  /**
   * 本清单的只读视图。
   *
   * <p>★ 只给 {@link MigrationInventoryTest} 用：那条断言把这份清单与<strong>磁盘上真实的迁移目录</strong>逐个比对，
   * 任何"新加了迁移却忘了登记"都会当场变红。换言之，{@link #MIGRATION_FILES} 的正确性<b>不再依赖"下次记得"</b>。
   */
  static List<String> migrationFiles() {
    return MIGRATION_FILES;
  }

  // ────────────────────────── 内部 ──────────────────────────

  /**
   * 把一份迁移的文本应用到"表 → 列"的累计视图上。
   *
   * <p>★ 只支持本仓实际用到的三种语句形态（{@code create table} / {@code add column} / {@code rename
   * column}）。刻意<strong>不写一个通用 SQL 解析器</strong>：那会在读不出来的时候静默给出空集合， 而"空集合"与"这张表没有这一列"在这条断言里是同一个结论 ——
   * 恒绿的经典成因。 认不出的语句一律由下面那两条断言（列清单相等）暴露出来，因为清单会缺项。
   */
  private static void applyMigrations(String sql, Map<String, LinkedHashSet<String>> tables) {
    Matcher create =
        Pattern.compile("(?i)create\\s+table\\s+(\\w+)\\s*\\(", Pattern.MULTILINE).matcher(sql);
    while (create.find()) {
      String table = create.group(1).toLowerCase();
      int bodyStart = create.end();
      int bodyEnd = endOfParentheses(sql, bodyStart);
      if (bodyEnd < 0) {
        continue;
      }
      LinkedHashSet<String> columns = tables.computeIfAbsent(table, key -> new LinkedHashSet<>());
      // create table 的正文按**顶层**逗号切：第一个词是列名（约束行以 constraint / primary / check 开头，被词表挡掉）。
      // ★ 必须按顶层切而不是 String.split(",")：CHECK 约束体里有嵌套括号与逗号
      //   （如 `check (status in ('A','B'))`），朴素切法会把枚举值当列名读进来 ——
      //   实测踩到过：列清单里凭空多了 status 的六个取值。
      for (String part : splitTopLevel(sql.substring(bodyStart, bodyEnd))) {
        String first = firstWord(part);
        if (first != null && !isConstraintKeyword(first)) {
          columns.add(first);
        }
      }
    }

    Matcher alter =
        Pattern.compile("(?i)alter\\s+table\\s+(\\w+)([^;]*);", Pattern.MULTILINE).matcher(sql);
    while (alter.find()) {
      String table = alter.group(1).toLowerCase();
      String body = alter.group(2);
      LinkedHashSet<String> columns = tables.computeIfAbsent(table, key -> new LinkedHashSet<>());
      Matcher add = Pattern.compile("(?i)add\\s+column\\s+(\\w+)", Pattern.MULTILINE).matcher(body);
      while (add.find()) {
        columns.add(add.group(1).toLowerCase());
      }
      Matcher rename =
          Pattern.compile("(?i)rename\\s+column\\s+(\\w+)\\s+to\\s+(\\w+)", Pattern.MULTILINE)
              .matcher(body);
      while (rename.find()) {
        columns.remove(rename.group(1).toLowerCase());
        columns.add(rename.group(2).toLowerCase());
      }
      // ★ 第四种形态：`drop column`（V54 起）。不认它的话，"删掉的列"会一直留在累计视图里 ——
      //   而那条列清单断言写的是"全量相等"，于是它会**比真实形状更旧**却照样绿。
      Matcher drop =
          Pattern.compile("(?i)drop\\s+column\\s+(\\w+)", Pattern.MULTILINE).matcher(body);
      while (drop.find()) {
        columns.remove(drop.group(1).toLowerCase());
      }
    }
  }

  /** {@code (} 之后第一个平衡的 {@code )} 的位置；找不到返回 -1。 */
  private static int endOfParentheses(String sql, int afterOpen) {
    int depth = 1;
    for (int i = afterOpen; i < sql.length(); i++) {
      char c = sql.charAt(i);
      if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
        if (depth == 0) {
          return i;
        }
      }
    }
    return -1;
  }

  /** 按<strong>顶层</strong>逗号切分（括号内的逗号不算分隔符）。 */
  private static List<String> splitTopLevel(String text) {
    List<String> parts = new ArrayList<>();
    int depth = 0;
    int start = 0;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
      } else if (c == ',' && depth == 0) {
        parts.add(text.substring(start, i));
        start = i + 1;
      }
    }
    parts.add(text.substring(start));
    return parts;
  }

  private static String firstWord(String text) {
    Matcher matcher = Pattern.compile("\\w+").matcher(text);
    return matcher.find() ? matcher.group().toLowerCase() : null;
  }

  /** 表级约束行的起始关键字（它们出现在 create table 的正文里，但不是列）。 */
  private static boolean isConstraintKeyword(String word) {
    return switch (word) {
      case "constraint", "primary", "unique", "foreign", "check", "exclude", "like" -> true;
      default -> false;
    };
  }

  /**
   * 去掉 {@code --} 行注释。
   *
   * <p>★ 必须去：本仓的迁移里大量注释<strong>正文就写着列名</strong>（"`path` 是物化路径…"），
   * 不去注释的文本扫描会把注释当成建表语句读。这是"读源码文本"那类断言最常见的假绿来源。
   */
  private static String stripComments(String sql) {
    return Pattern.compile("--[^\\n]*").matcher(sql).replaceAll("");
  }

  /**
   * 读一个迁移文件的原文。
   *
   * <p>★ 读<strong>源码树</strong>，不读 classpath（{@code #267} 判据 3，2026-11-01 改）。
   *
   * <p>为什么：{@code mvn test} 会 {@code process-resources}，但<strong>删文件不会从 {@code target/classes}
   * 里消失</strong>。本机实测踩到过 —— {@code
   * target/classes/db/migration/knowledge/V59__knowledge_segment_soft_delete.sql} 存在（构建残留），而 {@code
   * src/main/resources} 里没有、{@code git} 也从未跟踪过它。 读 classpath
   * 的话，这份残影会让"某个名字在迁移目录里一次都没出现过"这类否定断言<strong>读到一份仓库里并不存在的 SQL</strong> —— 本机绿/红与 CI
   * 不一致，而且没有任何读数能指出原因。
   *
   * <p>★ 找不到就<strong>抛</strong>，不退回 classpath：退回等于把这个盲区重新打开，还多了一层"有时读源码、有时读残影"的不可预测。 清单与磁盘的一致性由
   * {@link MigrationInventoryTest} 守（它读同一份源码目录），所以"这里找不到"只可能是清单错了或跑法不对， 两种都该当场报出来。
   */
  private static String read(String relative) {
    Path file = migrationSourceRoot().resolve(relative);
    if (!Files.isRegularFile(file)) {
      throw new GateBrokenException(
          "找不到迁移源码文件：" + file.toAbsolutePath() + " —— 本断言读的是源码树，不读 classpath（#267 判据 3）");
    }
    try {
      return Files.readString(file, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException("读迁移源码文件失败：" + file.toAbsolutePath(), e);
    }
  }

  /**
   * 迁移目录的<strong>源码</strong>位置 —— 本类与 {@link MigrationInventoryTest} <strong>共用这一处</strong>。
   *
   * <p>两个候选覆盖两种真实跑法：① surefire 的 {@code user.dir} = {@code backend/}（CI 与本仓的 {@code cd backend &&
   * mvn test}）；② {@code user.dir} = 仓库根（{@code mvn -f backend/pom.xml test}、IDE
   * 默认）。都不是就<strong>直接失败并打印工作目录</strong> —— 不能"找不到就当空集"（那会让全部形状断言恒绿）。
   */
  static Path migrationSourceRoot() {
    Path direct = Path.of("src", "main", "resources", MIGRATION_ROOT);
    if (Files.isDirectory(direct)) {
      return direct;
    }
    Path nested = Path.of("backend", "src", "main", "resources", MIGRATION_ROOT);
    if (Files.isDirectory(nested)) {
      return nested;
    }
    throw new GateBrokenException(
        "找不到迁移源码目录（当前工作目录 = " + Path.of("").toAbsolutePath() + "）—— 本断言拒绝把「读不到」当成「空集」");
  }

  /**
   * 「闸门自身失效」——**读不到被检查的对象**，与「读到的内容不合规」是两档（`#332` 判据 2）。
   *
   * <p>★ 为什么要有这个类型：{@code verify_permissions.py} 与 {@code check_pending_endpoints.py}
   * 能用退出码分档（{@code 3} = 闸门自身失效 / {@code 1} = 检查不通过），而 Java 测试没有退出码 ——
   * 唯一能被一眼分辨的东西就是<strong>异常类型与消息前缀</strong>。所以这里继承 {@link IllegalStateException}（既有 {@code catch}
   * 行为不变），但类型名与消息前缀都写明是哪一档。
   *
   * <p>★ 判据：看到 {@code GateBrokenException} 去修<strong>读法</strong>（路径、锚点、工作目录），看到
   * 断言失败去修<strong>产品</strong>。两者混在一起的代价在 `#346` 付过一次：{@code NAV} 期望表少两项， 报出来像是权限配错了。
   */
  static final class GateBrokenException extends IllegalStateException {
    GateBrokenException(String message) {
      super("闸门自身失效：" + message);
    }
  }

  /**
   * 自检（`#332` 判据 1/3 在 Java 侧的等价物）：故意读一个不存在的文件，必须抛 {@link GateBrokenException}。
   *
   * <p>★ 为什么必须造一次：「读不到」是异常路径，平时永远不执行 —— 没有这条，{@code GateBrokenException}
   * 就只是一段没人验过的代码，而它恰恰是「闸门坏了」的唯一出口。
   */
  static void selfCheckUnreadableAnchorFailsAsGateBroken() {
    try {
      read("__no_such_migration__.sql");
    } catch (GateBrokenException expected) {
      return;
    }
    throw new AssertionError("读一个不存在的迁移文件没有抛 GateBrokenException —— 「读不到」又被当成「空集」了（#332 判据 2）");
  }

  /** 供断言消息拼接：把一个集合渲染成稳定的多行文本（diff 在消息里就能看）。 */
  static String render(Iterable<String> values) {
    StringBuilder text = new StringBuilder();
    Set<String> rendered = new LinkedHashSet<>();
    for (String value : values) {
      if (rendered.add(value)) {
        text.append("\n  ").append(value);
      }
    }
    return text.toString();
  }
}
