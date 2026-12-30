package com.kaoyan.studio.modules.governance;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 题目及相关对象的字段治理契约。后端运行时唯一权威源，供治理页、发布白名单和引入边界复用。
 * 共享只消费不可变发布包并生成本地副本；原始私有题、个人状态和视图不进入共享链路。
 */
@Service
public class AttributeGovernanceService {
    public record FieldPolicy(
            String field, String label, String layer, String owner, String namespace, String writer,
            boolean programDependency, String publishRule, String importRule, String updateRule,
            String runtimeImpact, String rationale) {}

    private static final List<FieldPolicy> FIELDS = buildFields();
    private static final ObjectMapper DEEP_COPY_MAPPER = new ObjectMapper();

    /** meta_json 中唯一登记为可选来源字段的白名单子键（其余 meta 键与 meta 整包仍为 NEVER）。 */
    public static final String META_EXAM_FIELD = "meta.exam";
    public static final Set<String> EXAM_KINDS = Set.of("PAST", "MOCK", "PREDICT");

    public Map<String, Object> contract() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("contractVersion", 4);
        out.put("sharingEnabled", true);
        out.put("principles", List.of(
                "题目本体、我的科目、我的标签、题型协议代码、来源出处、题库组织、个人学习状态和视图配置分别归属",
                "科目属于用户自己的「我的科目」（uid 命名空间）：发布时携科目名称快照，引入时按名匹配或新建本地科目；题型固定为四种协议代码",
                "标签也属于用户自己的「标签管理」（uid 命名空间，个人分类模块已删除）：包里展示并同步题目标签快照，引入时按（类别名, 标签名）匹配本地标签、没有自动新建",
                "一次发布即一个含任意题目的共享包（标题、简介与包级标签），包不可变；引入一律复制为本人本地题目，作者后续重发或撤回不影响已复制题",
                "个人作答、错题池、笔记、收藏与个人标签视图不跨账号强制覆盖：已引入复用的本地副本保留接收方自己的标签"
        ));
        out.put("layers", List.of(
                layer("IDENTITY_ACCESS", "身份、归属与版本", "本地主键、归属人、可见范围、修订号与时间戳；不是题面内容"),
                layer("PUBLIC_BODY", "题目公共本体", "题干、选项、题图、答案、解析、满分与公开评分配置；发布后按不可变版本管理"),
                layer("MY_SUBJECT_PROTOCOL", "我的科目与固定题型协议", "subject_code 属于当前用户 uid 命名空间；题型固定四种协议代码 choice/multi/fill/essay"),
                layer("SOURCE_PROVENANCE", "来源出处与原始结构", "原卷题号、教材/章节/卷内位置与出处备注；发布需审核，不能当私有题 ID 直接复用"),
                layer("BANK_ORGANIZATION", "题库容器组织", "题库成员关系与库内默认顺序；属于题库版本，题库可共享但题目不反向隶属题库"),
                layer("MY_TAG_PROTOCOL", "我的标签命名空间", "标签分类与标签按 uid 隔离；题目标签映射按 (uid, question_id, tag_id) 归属当前用户"),
                layer("PERSONAL_ORGANIZATION", "个人章节组织", "个人章节覆盖等本人视图组织，位于 uid 命名空间，不随包同步"),
                layer("PERSONAL_STATE", "个人学习状态与隐私", "首刷/复现、错题池、星标、笔记、作答图片与报告；永不随题目包默认发布"),
                layer("VIEW_ORGANIZATION", "视图与挂载", "视图有序题单、过滤/展示配置、菜单与空间挂载；视图始终私有")
        ));
        out.put("subjectPolicy", Map.of(
                "questionField", "studio_question.subject_code",
                "userSubjectTable", "studio_user_subject",
                "questionWrite", "OWNER_MY_SUBJECT_CODE_ONLY",
                "dictDirectWrite", "SUBJECT_OWNER",
                "crossUserMapping", "MAP_OR_CREATE_MY_SUBJECT_BY_NAME",
                "tagTable", "studio_tag(uid 隔离)",
                "tagCategoryTable", "studio_tag_category(uid 隔离)",
                "tagMappingTable", "studio_question_tag(uid, question_id, tag_id)",
                "tagCrossUserMapping", "MAP_OR_CREATE_MY_TAG_BY_CATEGORY_AND_NAME"
        ));
        out.put("fields", FIELDS);
        return out;
    }

    /**
     * 公共题发布投影（仅 INCLUDE 字段）。
     * 深拷贝输出，调用方修改投影里的 opts/figures/modules 等嵌套对象时不会反向污染源 Map。
     */
    public Map<String, Object> publicBodyProjection(Map<String, Object> source) {
        return publicBodyProjection(source, Set.of());
    }

    /**
     * 公共题发布投影：
     * - 默认复制全部 publishRule=INCLUDE 字段；
     * - publishRule=OPTIONAL_REVIEW 字段只有在 approvedOptionalFields 显式列明时才放行；
     * - NEVER 字段、未知字段即使传入 approvedOptionalFields 也不会放行；
     * - 所有值经 Jackson 树转换做深拷贝，不共享可变引用。
     */
    public Map<String, Object> publicBodyProjection(Map<String, Object> source, Set<String> approvedOptionalFields) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (source == null) return out;
        Set<String> approved = approvedOptionalFields == null ? Set.of() : approvedOptionalFields;
        for (FieldPolicy p : FIELDS) {
            if (META_EXAM_FIELD.equals(p.field()) || !source.containsKey(p.field())) continue;
            boolean allow = "INCLUDE".equals(p.publishRule())
                    || ("OPTIONAL_REVIEW".equals(p.publishRule()) && approved.contains(p.field()));
            if (allow) out.put(p.field(), deepCopy(source.get(p.field())));
        }
        if (approved.contains(META_EXAM_FIELD)) {
            Map<String, Object> exam = sanitizeExamProvenance(source.get("meta"));
            if (exam != null) out.put("meta", Map.of("exam", exam));
        }
        return out;
    }

    /**
     * 严格清洗 meta.exam 白名单子对象：只保留合法的 year（1900–2100 整数）与 kind（PAST/MOCK/PREDICT），
     * 其余子键与 meta 下其它键一律丢弃。不合法返回 null（宁可不携带也不猜错）。
     */
    public static Map<String, Object> sanitizeExamProvenance(Object metaObj) {
        if (!(metaObj instanceof Map<?, ?> meta)) return null;
        Object exObj = meta.get("exam");
        if (!(exObj instanceof Map<?, ?> ex)) return null;
        Object yearRaw = ex.get("year");
        Integer year = null;
        if (yearRaw instanceof Number n) {
            double dv = n.doubleValue();
            if (!Double.isNaN(dv) && !Double.isInfinite(dv) && dv == Math.floor(dv)) year = (int) dv;
        } else if (yearRaw instanceof String s && s.trim().matches("\\d{4}")) {
            year = Integer.parseInt(s.trim());
        }
        if (year == null || year < 1900 || year > 2100) return null;
        String kind = ex.get("kind") == null ? "" : String.valueOf(ex.get("kind")).trim();
        if (!EXAM_KINDS.contains(kind)) return null;
        Map<String, Object> clean = new LinkedHashMap<>();
        clean.put("year", year);
        clean.put("kind", kind);
        return clean;
    }

    private static Object deepCopy(Object value) {
        if (value == null) return null;
        return DEEP_COPY_MAPPER.convertValue(DEEP_COPY_MAPPER.valueToTree(value), Object.class);
    }

    public List<FieldPolicy> fields() {
        return FIELDS;
    }

    private static Map<String, String> layer(String code, String name, String desc) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("name", name);
        m.put("description", desc);
        return m;
    }

    private static List<FieldPolicy> buildFields() {
        List<FieldPolicy> l = new ArrayList<>();
        // 身份、归属、版本
        add(l, "id", "本地题目主键", "IDENTITY_ACCESS", "PLATFORM_DB", "LOCAL_DB", "SYSTEM_INSERT", false, "NEVER", "NEW_LOCAL_ID", "LOCAL_ONLY", "跨库直接复用会撞主键", "本地自增 ID 只在当前数据库有意义");
        add(l, "qid", "业务题号", "SOURCE_PROVENANCE", "SOURCE", "SOURCE_OR_ORIGIN", "EDITOR_OR_ORIGIN", false, "OPTIONAL_REVIEW", "ORIGIN_REF", "NEW_VERSION_ONLY", "来源追溯与展示，不参与跨用户主键", "私有题已加归属前缀，公共题未来仍需来源标识区分");
        add(l, "scopeType", "归属范围", "IDENTITY_ACCESS", "OWNER", "RESOURCE", "SYSTEM", true, "NEVER", "NEW_LOCAL_COPY", "LOCAL_ONLY", "决定 SYSTEM/USER 读写权限", "不能把来源 SYSTEM/USER 标记直接套到接收方私有副本");
        add(l, "uid", "归属用户 uid", "IDENTITY_ACCESS", "OWNER", "USER", "SYSTEM", true, "NEVER", "NEW_LOCAL_OWNER", "LOCAL_ONLY", "个人数据隔离键", "来源 uid 不能泄露或写入接收方资源归属");
        add(l, "qrev", "编辑修订号", "IDENTITY_ACCESS", "QUESTION", "QUESTION_ROW", "SYSTEM", true, "NEVER", "NEW_VERSION_ID", "NEW_VERSION_ONLY", "行内修订计数", "未来共享用独立发布版本号，不复用本地行修订号");
        add(l, "createdBy", "创建人", "IDENTITY_ACCESS", "OWNER", "USER", "SYSTEM", false, "NEVER", "NEVER_IMPORT", "NEVER_SYNC", "审计归属", "属于本地审计");
        add(l, "createdAt", "创建时间", "IDENTITY_ACCESS", "QUESTION", "QUESTION_ROW", "SYSTEM", false, "NEVER", "NEW_LOCAL_TIME", "NEVER_SYNC", "本地创建时间", "本地容器或副本时间");
        add(l, "updatedAt", "更新时间", "IDENTITY_ACCESS", "QUESTION", "QUESTION_ROW", "SYSTEM", false, "NEVER", "NEW_LOCAL_TIME", "NEVER_SYNC", "本地修改时间", "由本地写入自动维护");

        // 公共本体与平台协议
        add(l, "stemMd", "题干 Markdown", "PUBLIC_BODY", "QUESTION_VERSION", "QUESTION_VERSION", "PUBLISHER_OR_FORK_OWNER", false, "INCLUDE", "BODY_VERSION", "PINNED_VERSION", "题卡渲染与判题输入", "核心题面，保留原卷版式与合法题图");
        add(l, "opts", "选项", "PUBLIC_BODY", "QUESTION_VERSION", "QUESTION_VERSION", "PUBLISHER_OR_FORK_OWNER", false, "INCLUDE", "BODY_VERSION", "PINNED_VERSION", "选择题选项展示与作答", "与题干同属题目版本");
        add(l, "figures", "题目配图", "PUBLIC_BODY", "QUESTION_VERSION", "QUESTION_VERSION_ASSETS", "PUBLISHER_OR_FORK_OWNER", false, "INCLUDE", "PUBLIC_ASSET_REF", "PINNED_VERSION", "题图渲染与权限过滤", "只准引用具备公共/授权访问能力的题图，禁止私有作答图 URL");
        add(l, "answerMd", "参考答案", "PUBLIC_BODY", "QUESTION_VERSION", "QUESTION_VERSION", "PUBLISHER_OR_FORK_OWNER", false, "INCLUDE", "BODY_VERSION", "PINNED_VERSION", "判分与解析展示", "盲答展示策略由视图控制，不改变本体");
        add(l, "analysisMd", "解析", "PUBLIC_BODY", "QUESTION_VERSION", "QUESTION_VERSION", "PUBLISHER_OR_FORK_OWNER", false, "INCLUDE", "BODY_VERSION", "PINNED_VERSION", "讲评与错题诊断", "公开本体解析与个人笔记分开");
        add(l, "correctLetters", "客观题标准选项字母", "PUBLIC_BODY", "DERIVED", "QUESTION_VERSION", "DERIVED_FROM_ANSWER", true, "INCLUDE", "BODY_VERSION", "PINNED_VERSION", "选项字母判分快捷口径", "仅由标准答案派生，不接受个人作答覆盖");
        add(l, "maxScore", "满分", "PUBLIC_BODY", "QUESTION_VERSION", "QUESTION_VERSION", "PUBLISHER_OR_FORK_OWNER", true, "INCLUDE", "BODY_VERSION", "PINNED_VERSION", "判分满分上限与卷面统计", "得分点上限与满分约束依赖它");
        add(l, "modules", "题卡模块配置", "PUBLIC_BODY", "QUESTION_VERSION", "QUESTION_VERSION", "PUBLISHER_OR_FORK_OWNER", true, "INCLUDE", "BODY_VERSION", "PINNED_VERSION", "题卡结构、官方答案锚点与判卷展示", "固定模块不可删等规则属于本体契约，发布前需结构校验");
        add(l, "subjectCode", "我的科目代码 subject_code", "MY_SUBJECT_PROTOCOL", "USER", "UID_SUBJECTS", "SUBJECT_OWNER", true, "SUBJECT_SNAPSHOT", "MAP_OR_CREATE_MY_SUBJECT", "LOCAL_ONLY", "题目筛选、个人空间 env.scope、英语科目自动识别（内置 204 或科目名含「英语」）", "不广播作者本地科目代码；包内记录科目名称/颜色快照，引入时按名匹配或新建我的科目");
        add(l, "qType", "固定题型代码 q_type", "FIXED_PROTOCOL", "PLATFORM", "FIXED_QTYPE_ENUM", "SYSTEM_PROTOCOL", true, "INCLUDE", "DIRECT_CODE", "LOCAL_ONLY", "客观判分路由、填空按空判分与题卡渲染", "固定为 choice/multi/fill/essay 四种，由程序判分语义定义，不开放动态字典写入");

        // 来源与混合元数据
        add(l, "bookName", "教材/资料名", "SOURCE_PROVENANCE", "SOURCE", "SOURCE_DOCUMENT", "EDITOR", false, "OPTIONAL_REVIEW", "ORIGIN_REF", "NEVER_OVERWRITE_LOCAL", "出处说明及旧数据推断兜底", "可作来源描述，不能跨用户硬编码推断科目");
        add(l, "chapterName", "原资料章节名", "SOURCE_PROVENANCE", "SOURCE", "SOURCE_DOCUMENT", "EDITOR", false, "OPTIONAL_REVIEW", "LOCAL_MAPPING", "NEVER_OVERWRITE_LOCAL", "章节展示与旧筛选", "来源章节名不等于接收方个人章节归类");
        add(l, "section", "卷内板块", "SOURCE_PROVENANCE", "SOURCE", "SOURCE_DOCUMENT", "EDITOR", false, "OPTIONAL_REVIEW", "ORIGIN_REF", "NEVER_OVERWRITE_LOCAL", "原卷结构展示与部分筛选", "属于来源卷结构描述");
        add(l, "part", "分部标识", "SOURCE_PROVENANCE", "SOURCE", "SOURCE_DOCUMENT", "EDITOR", false, "OPTIONAL_REVIEW", "ORIGIN_REF", "NEVER_OVERWRITE_LOCAL", "来源版式定位", "随来源信息提供，不作个人标签");
        add(l, "subNo", "小问序号", "SOURCE_PROVENANCE", "SOURCE", "SOURCE_DOCUMENT", "EDITOR", false, "OPTIONAL_REVIEW", "ORIGIN_REF", "NEVER_OVERWRITE_LOCAL", "题号/小问定位", "题面结构来源信息");
        add(l, "sourceNote", "出处补充说明", "SOURCE_PROVENANCE", "SOURCE", "SOURCE_DOCUMENT", "EDITOR", false, "OPTIONAL_REVIEW", "OPTIONAL_ORIGIN_TEXT", "NEVER_OVERWRITE_LOCAL", "出处次级展示", "发布前确认不含内部批注");
        add(l, "meta", "混合 meta_json", "SOURCE_PROVENANCE", "MIXED_UNDECLARED", "UNSTRUCTURED_JSON", "MIXED", false, "NEVER", "NEVER_IMPORT_RAW", "NEVER_SYNC", "内容不确定，可能含迁移指针与内部标记", "禁止整包发布；仅允许下方 meta.exam 白名单子键按审核携带");
        add(l, META_EXAM_FIELD, "真题年份与卷种扩展（meta.exam）", "SOURCE_PROVENANCE", "SOURCE", "EXAM_PROVENANCE_JSON", "EDITOR_OR_ORIGIN", false, "OPTIONAL_REVIEW", "OPTIONAL_ORIGIN_META_EXAM", "NEVER_OVERWRITE_LOCAL", "历年真题来源年份与真题/预测/模拟分层统计", "从 meta_json.exam 白名单提取 {year,kind}，需显式审核勾选才随出处携带；其余 meta 键绝不发布");

        // 题库、公共标签与个人分类
        add(l, "labels", "发布包公共标签描述", "BANK_ORGANIZATION", "QUESTION_VERSION", "SEMANTIC_LABEL", "PUBLISHER", false, "EXPLICIT_DESCRIPTOR", "RECIPIENT_LOCAL_CATEGORY_OR_IGNORE", "NEVER_OVERWRITE_LOCAL", "共享发现与接收方本地归类", "只含名称与颜色，不含 studio_tag id；仅作包展示检索标签，与题目上的「我的标签」互不混写");
        add(l, "bankRefs", "当前可见题库引用", "BANK_ORGANIZATION", "BANK", "BANK_ID", "BANK_OWNER", false, "NEVER", "NEVER_IMPORT_RAW", "NEVER_SYNC", "当前请求者可见的库归属列表", "查询结果中的 bankRefs 随查看者权限变化，不是题目本体字段");
        add(l, "bankMembership", "题库成员与默认顺序", "BANK_ORGANIZATION", "BANK", "BANK_ID", "BANK_OWNER", false, "CONTAINER", "CONTAINER_COPY", "BANK_RELEASE_UPDATE", "题库题目集合与顺序", "只共享成员关系与库内顺序，写入接收方新建的本地题库壳");
        add(l, "tags", "题目标签（我的标签）", "MY_TAG_PROTOCOL", "USER", "UID_TAGS", "QUESTION_READER", false, "INCLUDE", "MAP_OR_CREATE_MY_TAG", "NEVER_OVERWRITE_LOCAL", "题目标签展示与按标签筛选；引入时同步到我的标签库", "标签分类与标签均按 uid 隔离；包内只存标签名/类别名/类别色快照（存 tags_json 列），引入按（类别名, 标签名）匹配、缺则自动新建，新建与复用均按并集补挂标签，复用不删除本地已有标签");
        add(l, "myMeta.chapterOverride", "个人章节覆盖", "PERSONAL_ORGANIZATION", "USER", "UID", "QUESTION_READER", false, "NEVER", "NEVER_IMPORT", "NEVER_SYNC", "本人章节视图覆盖", "不修改公共题 chapterName，也不跟随他人覆盖");

        // 个人状态与视图
        add(l, "myMeta.starred", "星标状态", "PERSONAL_STATE", "USER", "UID", "QUESTION_READER", false, "NEVER", "NEVER_IMPORT", "NEVER_SYNC", "个人快速标记", "收藏业务另有收藏夹模型，均不随题发布");
        add(l, "myMeta.inPool", "是否在错题池", "PERSONAL_STATE", "USER", "UID", "LEARNING_ENGINE", true, "NEVER", "NEVER_IMPORT", "NEVER_SYNC", "错题池成员镜像与统计", "只能由接收方自己的作答/池操作产生");
        add(l, "myMeta.poolManualOut", "手动移出池镜像", "PERSONAL_STATE", "USER", "UID", "LEARNING_ENGINE", true, "NEVER", "NEVER_IMPORT", "NEVER_SYNC", "错题池移出语义", "个人池历史，不可覆盖");
        add(l, "first", "首刷作答摘要", "PERSONAL_STATE", "USER", "UID", "GRADING_ENGINE", true, "NEVER", "NEVER_IMPORT", "NEVER_SYNC", "首刷成绩、对错与作答展示", "首刷档案是用户私有学习记录");
        add(l, "answerRecord", "完整首刷档案", "PERSONAL_STATE", "USER", "UID", "GRADING_ENGINE", true, "NEVER", "NEVER_IMPORT", "NEVER_SYNC", "作答内容、得分点与判卷详情", "可能含手写作答图片和私密内容");
        add(l, "drillStatus", "复现四态", "PERSONAL_STATE", "USER", "UID", "DRILL_ENGINE", true, "NEVER", "NEVER_IMPORT", "NEVER_SYNC", "复现筛选与进度", "四态只属于当前用户的当前复现状态");
        add(l, "drillState", "复现档案详情", "PERSONAL_STATE", "USER", "UID", "DRILL_ENGINE", true, "NEVER", "NEVER_IMPORT", "NEVER_SYNC", "复现状态与时间戳", "不可随题同步");
        add(l, "recentAttempts", "历史作答记录", "PERSONAL_STATE", "USER", "UID", "GRADING_ENGINE", true, "NEVER", "NEVER_IMPORT", "NEVER_SYNC", "首刷与复现历史合并展示", "含个人作答和判分轨迹");
        add(l, "poolInfo", "错题池详情", "PERSONAL_STATE", "USER", "UID", "POOL_ENGINE", true, "NEVER", "NEVER_IMPORT", "NEVER_SYNC", "池状态、手动状态与统计", "属于个人错题池模块");
        add(l, "noteCount", "我的相关笔记数", "PERSONAL_STATE", "USER", "UID", "DERIVED_LOCAL", false, "NEVER", "NEVER_IMPORT", "NEVER_SYNC", "个人笔记角标", "由本人笔记关系派生；笔记内容本身也只能走独立显式分享");
        add(l, "mountedViews", "相关视图列表", "VIEW_ORGANIZATION", "VIEW", "VIEW_ID", "VIEW_OWNER", false, "NEVER", "NEVER_IMPORT", "NEVER_SYNC", "查看该题被本人哪些视图引用", "视图始终私有，不能随题共享");
        add(l, "viewConfig", "视图题单/过滤/展示配置", "VIEW_ORGANIZATION", "VIEW", "VIEW_ID", "VIEW_OWNER", true, "NEVER", "NEVER_IMPORT", "NEVER_SYNC", "研习、复现与作答流程", "共享只发生在题库；视图如需模板应实例化为本人新私有视图");
        return List.copyOf(l);
    }

    private static void add(List<FieldPolicy> list, String field, String label, String layer, String owner, String namespace,
                            String writer, boolean programDependency, String publishRule, String importRule,
                            String updateRule, String runtimeImpact, String rationale) {
        list.add(new FieldPolicy(field, label, layer, owner, namespace, writer, programDependency, publishRule, importRule,
                updateRule, runtimeImpact, rationale));
    }
}


