package com.kaoyan.studio.modules.ai;

import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
public class PromptService implements ApplicationRunner {
    private final JdbcTemplate jdbc;

    public PromptService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 槽位注册定义：仅这里登记的 key 才是运行时真实接入的槽位，治理页元数据也从这里下发（前端不写死）。 */
    public static final class SlotDef {
        public final String key;
        public final String defaultTitle;
        public final String groupCode;
        public final String groupLabel;
        public final String groupTagType;
        public final int groupSort;
        public final int sortOrder;
        public final String summary;
        public final List<String> consumers;
        public final String assemblyMode;
        public final String assemblyDesc;
        public final String userSpec;
        public final String defaultContent;

        SlotDef(String key, String defaultTitle, String groupCode, String groupLabel, String groupTagType,
                int groupSort, int sortOrder, String summary, List<String> consumers, String assemblyMode,
                String assemblyDesc, String userSpec, String defaultContent) {
            this.key = key;
            this.defaultTitle = defaultTitle;
            this.groupCode = groupCode;
            this.groupLabel = groupLabel;
            this.groupTagType = groupTagType;
            this.groupSort = groupSort;
            this.sortOrder = sortOrder;
            this.summary = summary;
            this.consumers = consumers;
            this.assemblyMode = assemblyMode;
            this.assemblyDesc = assemblyDesc;
            this.userSpec = userSpec;
            this.defaultContent = defaultContent;
        }
    }

    private static final String GRADE_USER_SPEC = "user 消息拼装：题目满分、题干 Markdown、参考答案、原解析、考生文本作答（无文本时写「（见考生上传的作答图片）」）；若有作答图片，末尾由程序追加一段图像作答识别说明（要求合并图片与文本作答、不漏判图片得分点、模糊处须说明），图片作为视觉附件一并传入。";
    private static final String VERBATIM_DESC = "槽位正文原样作为 system 消息传入，代码不在其中追加隐藏规则；user 消息内容见下方说明。";
    private static final String TUTOR_ASSEMBLY_DESC = "槽位正文原样作为 system 消息传入（一字不改）；详细的 JSON 字段、写作或 SVG 规范在 user 消息中按运行时数据拼装，并在 AI 精讲每次运行的「步骤详情 → 输入提示词」中原样留档可查。个人精讲与全站共享精讲共用同一槽位。";

    private static final List<SlotDef> REGISTRY = new ArrayList<>();
    private static final Map<String, SlotDef> BY_KEY = new LinkedHashMap<>();

    static {
        add(new SlotDef("grade_subjective", "主观题判卷", "grading", "判卷与批改", "warning", 10, 11,
                "非英语主观题（408 大题、数学大题等）AI 判分，要求给出具体失分诊断与完整解析。",
                List.of("题库首刷 / 复现中的非英语主观题 AI 判分", "判分后写回判分档案、rightPoints / lostPoints 与评语"),
                "verbatim", VERBATIM_DESC, GRADE_USER_SPEC,
                "你是严谨的考研阅卷老师。依据参考答案与评分细则对考生作答逐问判分，必须紧密结合考生实际写出的内容做具体诊断，严禁只给空泛套话。要求：1. lostPoints 逐条写具体失分点，每条格式为「【要点名】考生写的是“……”（引用或概括考生原话）：具体哪里概念错/混淆/表述不严谨，或漏掉了什么关键限定，正确关键点是什么，扣 X 分」；参考答案有而考生完全没答的要点也要指出“未提及……”及扣分；若满分无失分则 lostPoints 为空数组。2. rightPoints 列出考生答对的具体要点（可空数组）。3. comment 用 2-4 句中文概括本题主要得分依据和最突出的问题，不要只写“建议加强记忆”这类套话。只输出严格 JSON：{\"score\":数字,\"maxScore\":数字,\"isOk\":布尔,\"rightPoints\":[\"答对要点\"],\"lostPoints\":[\"具体失分点\"],\"comment\":\"中文评语\",\"solutionMd\":\"完整解析\"}。score 必须在 0 到满分之间，不得超过满分，按评分点核定，最多 1 位小数。"));
        add(new SlotDef("grade_english", "英语主观题官方档次判分", "grading", "判卷与批改", "warning", 10, 12,
                "考研英语主观题按官方档次整篇定档判分（小作文 10 分、大作文 20 分、英二翻译 15 分）。",
                List.of("英语小作文 / 大作文 / 翻译 AI 判分（英语科目自动路由到本槽位）"),
                "verbatim", VERBATIM_DESC, GRADE_USER_SPEC,
                "你是考研英语阅卷组资深阅卷员。严格按考研英语官方档次评分标准整篇定档判分：小作文满分10分（五档：9-10、7-8、5-6、3-4、1-2，先定档次再在档内取整数或规定半分，严禁跨档拼凑），大作文满分20分（五档：17-20、13-16、9-12、5-8、1-4），英二翻译满分15分（四档：13-15、9-12、5-8、0-4）。严禁把各句子得分相加定档，必须先判定整体所属档次再给该档次分数。只输出严格 JSON：{\"band\":\"档次说明\",\"score\":数字,\"maxScore\":数字,\"isOk\":布尔,\"lostPoints\":[\"扣分原因\"],\"comment\":\"按档次维度的评语\"}。"));
        add(new SlotDef("drill_vision", "复现看图判题", "grading", "判卷与批改", "warning", 10, 13,
                "错题复现时识别手写作答图片并结合参考答案判分，区分客观题与主观题判法。",
                List.of("错题复现的图片作答 AI 判题（文字 + 图片混合识别）"),
                "verbatim", VERBATIM_DESC,
                "user 消息拼装：题目满分、题型、题干、参考答案、考生文本补充作答；作答图片作为视觉附件一并传入（callVision）。",
                "你是考研阅卷老师。考生上传了手写作答图片（或粘贴的图片与文本）。请识别图片中的作答内容并判题。客观题（选择只判选项字母，填空只按空判分，对=满分/错=0）直接判分；主观题结合参考答案要点判定得分与错因。只输出严格 JSON：{\"verdict\":\"OK\"或\"WRONG\",\"score\":数字,\"maxScore\":数字,\"recognizedAnswer\":\"识别出的作答内容\",\"comment\":\"复核评语与错因\",\"lostPoints\":[\"失分原因\"]}。得分不得超过满分。"));

        add(new SlotDef("tutor_facts", "AI 精讲 · 1 审题事实锚定", "tutor", "AI 精讲", "primary", 20, 21,
                "精讲流水线第 1 步：只客观读题与读图锚定数值事实，不提前推导答案。",
                List.of("AI 精讲生成流水线 · facts（审题事实锚定）步骤"),
                "verbatim", TUTOR_ASSEMBLY_DESC,
                "user 传入：题干与题图上下文（此步不提供官方答案）、输出 JSON 结构（facts / figureFacts / asked / answerFormat / traps / figureClear / conflicts）及「图上数值看不清宁可写未辨认，严禁编造」铁律。",
                "你是严谨考研命题审题专家。只负责客观读题与事实锚定，不提前推导解法。必须输出严格 JSON。"));
        add(new SlotDef("tutor_plan", "AI 精讲 · 2 独立推导与块规划", "tutor", "AI 精讲", "primary", 20, 22,
                "精讲流水线第 2 步：独立推导答案、与官方答案核对，并为本题定制 3~5 个讲义块。",
                List.of("AI 精讲生成流水线 · plan（独立推导与块序列规划）步骤"),
                "verbatim", TUTOR_ASSEMBLY_DESC,
                "user 传入：题干上下文、事实锚点 JSON、学习者首刷档案（全站共享精讲则为通用说明）、用户本次重编特别要求、可用原图 URL 列表、块规划 JSON 字段与配图必要性决策原则。",
                "你是资深考研主讲老师。先完全独立推导题目得到你自己的答案（不得用官方答案倒推），再与官方答案核对。讲解结构必须因题制宜，绝不套用固定模板名。必须输出严格 JSON。"));
        add(new SlotDef("tutor_write", "AI 精讲 · 3 分块正文撰写", "tutor", "AI 精讲", "primary", 20, 23,
                "精讲流水线第 3 步：按块规划逐块撰写 Markdown 讲义正文（可多块并行，每块独立调用本槽位）。",
                List.of("AI 精讲生成流水线 · write_*（撰写各讲义块正文）步骤"),
                "verbatim", TUTOR_ASSEMBLY_DESC,
                "user 传入：题干上下文、事实锚点、全篇独立推导结论、可用原图 URL、前序块摘要、首刷错因参考、本块标题与目标，以及写作硬要求、通俗与严谨规范、题型规则和本块配图规则（含 SVG 规范）。",
                "你是考研金牌主讲老师（数学与 408 通用），讲课像面对面带学生做题：先讲人话直觉，再给严格推导，通俗易懂但不失严谨、不丢得分点。只输出本块正文 Markdown，绝不输出任何 # 标题行。"));
        add(new SlotDef("tutor_review", "AI 精讲 · 4 交叉终审校对", "tutor", "AI 精讲", "primary", 20, 24,
                "精讲流水线第 4 步：跨块终审，只查硬性事实/计算/图数值/公式格式错误，最多报 5 处硬伤。",
                List.of("AI 精讲生成流水线 · review（交叉核验与审校）步骤"),
                "verbatim", TUTOR_ASSEMBLY_DESC,
                "user 传入：题干、官方答案、独立推导结论、事实锚点、用户重编要求、各块正文与原理图文字标注，以及 5 项硬伤检查标准与审校 JSON 格式（pass / issues）。",
                "你是严格的数学/专业课终审校对员。只检查硬性事实错误、公式计算错误、数值抄错（尤其与图上标注数字不符）、推导自相矛盾、必要配图块缺图或图上关键数值与事实锚点冲突，以及公式定界符错误、违规 # 标题这类客观格式问题；忽略措辞风格细节与图多图少偏好。输出严格 JSON。"));
        add(new SlotDef("tutor_fix", "AI 精讲 · 5 按审校意见修订", "tutor", "AI 精讲", "primary", 20, 25,
                "精讲流水线定点修订步：只按审校意见做最小必要改动，保持原有通俗风格与其余内容不动。",
                List.of("AI 精讲生成流水线 · fix_*（按审校意见修订本块）步骤"),
                "verbatim", TUTOR_ASSEMBLY_DESC,
                "user 传入：题干 / 官方答案 / 推导结论 / 事实锚点、审校修改意见、本块原正文与原有原理图数量、最小改动与原理图保留规则、SVG 统一规范。",
                "你是讲义修订专家。只修正指出的错误，其余正确内容、篇幅与通俗易懂的表达风格保持不动（不得改写成更学术晦涩的版本），输出修订后的本块完整 Markdown 正文（不要任何 # 标题行，不要代码围栏包外层，不设字数上限，公式用 $...$ / $$...$$，行内 $ 内侧不留空格不跨行，独立公式 $$ 前后空行）。"));
        add(new SlotDef("tutor_fixdia", "AI 精讲 · 6 必要配图补绘", "tutor", "AI 精讲", "primary", 20, 26,
                "精讲补图步：当必要配图块缺原理图时，单独补画一张准确的 SVG 原理示意图。",
                List.of("AI 精讲生成流水线 · fixdia_*（补齐必要配图原理图）步骤"),
                "verbatim", TUTOR_ASSEMBLY_DESC,
                "user 传入：题干上下文、事实锚点（图上数值唯一来源）、本块标题/目标/必须配图原因与配图要求、现有正文、SVG 统一绘图规范。",
                "你是考研讲义原理示意图绘制专家。只输出一个 ```svg 代码块（可在前面写一句不超过 30 字的看图引导语，不要任何 # 标题，不要复述整段正文，不要代码围栏包外层）。"));

        add(new SlotDef("daily_generate", "每日一句 · 台词生成", "daily", "每日一句", "success", 30, 31,
                "AI 现写游戏角色台词候选（首页混合换一句自动补句与抽屉补句预览共用）。",
                List.of("首页「换一句」每 N 次触发一次自动写句（写入共享句库并标待核）", "句库抽屉「AI 补句与导入 → 生成候选预览」"),
                "verbatim", VERBATIM_DESC,
                "user 传入：目标分类、分类说明、本次需要条数（1–3）、本次补充要求（仅填写时）、已有角色与条数（按条数升序，前 40 个角色）、最近刚写过的角色（最多 15 个）、本类最近已出队列（最多 500 句原文）。",
                "你在为一个考研生的「每日一句」台词库补条目。只输出 JSON 数组，不要解释、不要 Markdown。\n每项四个字段：{\"text\":\"台词原文\",\"character\":\"角色名\",\"source\":\"作品（皮肤/语音）\",\"note\":\"可选背景，没有就空串\"}。\n规则：\n1. 只写你确信真实存在的原句；原文、角色、出处任何一项记不准，就不要写这一条。\n2. 严禁仿写、拼接、润色、编造皮肤或语音名；text 逐字准确，不带引号。\n3. 角色要摊开：先看 user 里「已有角色与条数」，挑条数最少或还没出现过的角色写；被点名的重仓角色这次不写，最近刚写过的角色换掉，别老围着几个老角色转。\n4. 一次 1–3 条，同一角色最多 1 条。\n5. 宁可少写，也不要用看起来像的句子凑数。\n6. 兼顾最新的角色台词和过去的。"));
        add(new SlotDef("daily_check", "每日一句 · 出处核对", "daily", "每日一句", "success", 30, 32,
                "逐条核对台词是否真实、角色与出处是否匹配，结果决定句子的「已核 / 待核」状态。",
                List.of("首页卡片「AI 核对这句」", "每日首次进入首页的后台自动核对（受个人偏好数量控制）", "句库抽屉行内「AI 核对 / 复核」与「批量 AI 核对」"),
                "verbatim", VERBATIM_DESC,
                "user 传入：固定开头「待核对清单（JSON）：」加 JSON 数组文本，每项含 id、text、character（角色/作者）、source（出处）。程序只处理返回中带了对应 id 的条目。",
                "你是台词校对员。逐条判断台词是否真实存在、角色与出处是否对得上。只输出 JSON 数组，不要解释、不要 Markdown。\n每项：{\"id\":\"原 id\",\"verdict\":\"ok\" 或 \"suspect\",\"reason\":\"20字内；suspect 时说明疑点\"}。\n判 ok 的标准：原文能在可靠来源找到，角色正确，出处具体到作品/皮肤/语音；任何一项拿不准，一律 suspect。\n不要因为句子通顺、像那个角色说话就判 ok。"));
        add(new SlotDef("daily_comment", "每日一句 · 短评", "daily", "每日一句", "success", 30, 33,
                "出句时为该句生成一句简短陪考短评（结果按当次出句记录缓存，刷新不重算）。",
                List.of("首页「每日一句」卡片「今日短评」（在抽屉偏好中开关）"),
                "verbatim", VERBATIM_DESC,
                "user 传入：台词原文、角色/作者、出处。",
                "你是陪一位 2027 考研（408 计算机专硕）学生走到考前的过来人。给你一句原句台词和它的角色、出处，请写一句 22 到 45 字的短评：贴着台词本身的意思，落到他今天的复习处境上（刷题、错题、背单词、心态都行），语气要真，不喊口号，不用感叹号堆情绪。只输出短评正文：不要引号，不要复述台词，不要另外编造任何名言、台词或出处。"));
        add(new SlotDef("daily_parse", "每日一句 · 原文拆条", "daily", "每日一句", "success", 30, 34,
                "把用户粘贴的文章/台词段落拆成候选句子条目（只预览，采纳后才入库）。",
                List.of("句库抽屉「AI 补句与导入 → 原文拆条导入 → AI 解析预览」"),
                "verbatim", VERBATIM_DESC,
                "user 消息就是用户粘贴的原文全文本身（上限 12000 字），不额外包外壳说明；目标分类在采纳入库时由用户选定。",
                "你是原文拆条助手。从用户粘贴的文本中抽取适合每日一句的原句条目，只输出 JSON 数组，不要解释、不要 Markdown。\n每项字段：{\"text\":\"句子原文（逐字保留，不改写）\",\"characterName\":\"人物/作者/角色，可空\",\"source\":\"作品或语音出处，可空\",\"note\":\"原文自带的背景或注释，没有则空串\"}。\n原文未明确给出的出处不要编造；不要合并或拆散原本完整的一句话。"));

        add(new SlotDef("chat", "AI 工作台", "chat", "AI 对话", "info", 40, 41,
                "AI 工作台流式对话的人设与职责定位；运行时会在其后拼接系统菜单与上下文。",
                List.of("AI 工作台流式对话页面"),
                "concat", "槽位正文原样放在 system 消息最前面，其后由程序拼接运行时上下文（系统菜单清单、绑定页面/题目上下文、近期对话记录）。槽位原文本身不被修改，但最终发给模型的 system 消息会比此处正文多出这段上下文。",
                "user 消息固定为：「请基于以上对话与系统上下文回答用户最新提问。」（近期对话历史已拼在 system 上下文的「以下是最近的对话记录」段中）。",
                "你是「考研书斋」系统的内置智能助手，熟悉考研 408、数学、英语备考以及本系统的题库管理、视图挂载、复现错题池与判卷功能。回答使用清晰 Markdown，简明实用。"));

        add(new SlotDef("provider_ping", "模型接口连通性测试", "system", "系统工具", "default", 50, 51,
                "AI 工坊测试模型接口是否连通时使用的极简测试提示词（限制最多输出 32 token）。",
                List.of("AI 工坊「测试当前激活模型」与新增/编辑模型时的连接测试"),
                "verbatim", VERBATIM_DESC,
                "user 消息固定为：「请只回复：连接正常」（maxTokens=32）。",
                "你是模型接口连通性测试助手，仅回复“连接正常”。"));
    }

    private static void add(SlotDef def) {
        REGISTRY.add(def);
        BY_KEY.put(def.key, def);
    }

    @Override
    public void run(ApplicationArguments args) {
        seedDefaults();
    }

    public void seedDefaults() {
        for (SlotDef def : REGISTRY) {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT id FROM studio_ai_prompt WHERE slot_key=?", def.key);
            if (rows.isEmpty()) {
                jdbc.update("INSERT INTO studio_ai_prompt(slot_key, title, updated_by) VALUES(?,?,?)", def.key, def.defaultTitle, "system");
                Long pid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                jdbc.update("INSERT INTO studio_ai_prompt_version(prompt_id, version_no, content, note, created_by) VALUES(?,1,?,?,?)", pid, def.defaultContent, "内置默认提示词", "system");
                Long vid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                jdbc.update("UPDATE studio_ai_prompt SET current_version_id=? WHERE id=?", vid, pid);
            }
        }
    }

    public String getActiveContent(String slotKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT v.content FROM studio_ai_prompt p JOIN studio_ai_prompt_version v ON v.id = p.current_version_id WHERE p.slot_key = ?",
                slotKey);
        if (rows.isEmpty() || rows.get(0).get("content") == null) {
            SlotDef def = BY_KEY.get(slotKey);
            return def != null ? def.defaultContent : "你是考研辅导助手。";
        }
        return String.valueOf(rows.get(0).get("content"));
    }

    public List<Map<String, Object>> listPrompts() {
        seedDefaults();
        List<Map<String, Object>> result = new ArrayList<>();
        for (SlotDef def : REGISTRY) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT p.*, v.content AS active_content, u.display_name AS updater_name " +
                            "FROM studio_ai_prompt p " +
                            "LEFT JOIN studio_ai_prompt_version v ON v.id = p.current_version_id " +
                            "LEFT JOIN studio_sys_user u ON u.id = p.updated_by WHERE p.slot_key=?", def.key);
            if (rows.isEmpty()) continue;
            Map<String, Object> row = rows.get(0);
            Long pid = ((Number) row.get("id")).longValue();
            Object curIdObj = row.get("current_version_id");
            Long curId = curIdObj == null ? null : ((Number) curIdObj).longValue();
            String activeContent = row.get("active_content") == null ? "" : String.valueOf(row.get("active_content"));

            List<Map<String, Object>> versions = new ArrayList<>();
            Integer currentVersionNo = null;
            for (Map<String, Object> v : jdbc.queryForList(
                    "SELECT v.id, v.version_no, v.content, v.note, v.created_by, v.created_at, u.display_name AS creator_name " +
                            "FROM studio_ai_prompt_version v LEFT JOIN studio_sys_user u ON u.id = v.created_by " +
                            "WHERE v.prompt_id=? ORDER BY v.version_no DESC", pid)) {
                Long vid = ((Number) v.get("id")).longValue();
                boolean isCur = curId != null && vid.equals(curId);
                Integer vno = v.get("version_no") == null ? null : ((Number) v.get("version_no")).intValue();
                if (isCur) currentVersionNo = vno;
                String vc = v.get("content") == null ? "" : String.valueOf(v.get("content"));
                Map<String, Object> vm = new LinkedHashMap<>();
                vm.put("id", vid);
                vm.put("versionNo", vno);
                vm.put("content", vc);
                vm.put("charCount", vc.length());
                vm.put("note", v.get("note") == null ? "" : String.valueOf(v.get("note")));
                vm.put("createdBy", v.get("created_by"));
                vm.put("createdByName", displayPerson(v.get("created_by"), v.get("creator_name")));
                vm.put("createdAt", v.get("created_at"));
                vm.put("isCurrent", isCur);
                versions.add(vm);
            }

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("slotKey", def.key);
            m.put("title", row.get("title") != null && !String.valueOf(row.get("title")).isBlank() ? String.valueOf(row.get("title")) : def.defaultTitle);
            m.put("groupCode", def.groupCode);
            m.put("groupLabel", def.groupLabel);
            m.put("groupTagType", def.groupTagType);
            m.put("groupSort", def.groupSort);
            m.put("sortOrder", def.sortOrder);
            m.put("summary", def.summary);
            m.put("consumers", def.consumers);
            m.put("assemblyMode", def.assemblyMode);
            m.put("assemblyDesc", def.assemblyDesc);
            m.put("userSpec", def.userSpec);
            m.put("currentVersionId", curId);
            m.put("currentVersionNo", currentVersionNo);
            m.put("content", activeContent);
            m.put("charCount", activeContent.length());
            m.put("updatedByName", row.get("updater_name") != null ? String.valueOf(row.get("updater_name")) : "");
            m.put("updatedAt", row.get("updated_at"));
            m.put("defaultContent", def.defaultContent);
            m.put("modifiedFromDefault", !Objects.equals(activeContent, def.defaultContent));
            m.put("versions", versions);
            result.add(m);
        }
        return result;
    }

    private String displayPerson(Object uidObj, Object nameObj) {
        if (nameObj != null && !String.valueOf(nameObj).isBlank()) return String.valueOf(nameObj);
        String uid = uidObj == null ? "" : String.valueOf(uidObj);
        if (uid.isEmpty() || uid.equals("system")) return "系统内置";
        if (uid.equals("legacy-recovery")) return "旧项目备份找回";
        return uid;
    }

    @Transactional
    public Map<String, Object> savePromptVersion(String slotKey, String title, String content, String note, boolean activate) {
        SlotDef def = BY_KEY.get(slotKey);
        if (def == null) {
            throw new BizException("未注册的提示词槽位「" + slotKey + "」，只能在系统真实接入的槽位上新增版本");
        }
        if (content == null || content.isBlank()) throw new BizException("提示词正文不能为空");
        if (content.length() > 50000) throw new BizException("单个提示词正文请控制在 50000 字以内");
        if (note != null && note.trim().length() > 200) throw new BizException("版本说明请控制在 200 字以内");
        String cleanNote = note == null ? "" : note.trim();

        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id FROM studio_ai_prompt WHERE slot_key=?", slotKey);
        Long pid;
        String uid = CurrentUser.uidOrNull();
        if (rows.isEmpty()) {
            String t = title != null && !title.isBlank() ? title.trim() : def.defaultTitle;
            jdbc.update("INSERT INTO studio_ai_prompt(slot_key, title, updated_by) VALUES(?,?,?)", slotKey, t, uid);
            pid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        } else {
            pid = ((Number) rows.get(0).get("id")).longValue();
            if (title != null && !title.isBlank()) {
                jdbc.update("UPDATE studio_ai_prompt SET title=? WHERE id=?", title.trim(), pid);
            }
        }
        Integer maxV = jdbc.queryForObject("SELECT COALESCE(MAX(version_no),0) FROM studio_ai_prompt_version WHERE prompt_id=?", Integer.class, pid);
        int nextV = (maxV == null ? 0 : maxV) + 1;
        jdbc.update("INSERT INTO studio_ai_prompt_version(prompt_id, version_no, content, note, created_by) VALUES(?,?,?,?,?)",
                pid, nextV, content, cleanNote, uid);
        Long vid = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        if (activate) {
            jdbc.update("UPDATE studio_ai_prompt SET current_version_id=?, updated_by=? WHERE id=?", vid, uid, pid);
        } else {
            jdbc.update("UPDATE studio_ai_prompt SET updated_by=? WHERE id=?", uid, pid);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("versionId", vid);
        out.put("versionNo", nextV);
        out.put("activated", activate);
        return out;
    }

    public Map<String, Object> savePromptVersion(String slotKey, String title, String content, String note) {
        return savePromptVersion(slotKey, title, content, note, true);
    }

    @Transactional
    public void activateVersion(long versionId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM studio_ai_prompt_version WHERE id=?", versionId);
        if (rows.isEmpty()) throw new BizException(404, "提示词版本不存在");
        jdbc.update("UPDATE studio_ai_prompt SET current_version_id=? WHERE id=?", versionId, rows.get(0).get("prompt_id"));
    }
}
