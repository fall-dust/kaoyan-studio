package com.kaoyan.studio.modules.ai;

import java.util.*;

/**
 * 内置提示词与共享片段的「默认模板种子」（唯一默认源）。
 * 仅在首次建库/补种或管理员点击「恢复内置默认」时使用；运行时真实读取数据库对象当前生效版本。
 * 规则文案统一放在默认模板里，业务代码只负责提供纯数据变量（vars），不再在 Java 字符串里藏规则。
 */
public final class PromptDefaults {
    private PromptDefaults() {}

    public static final class Def {
        public final String key;
        public final String objectType; // RUNTIME / FRAGMENT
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
        public final String defaultUserTemplate;
        public final List<Map<String, Object>> variables;

        Def(String key, String objectType, String defaultTitle, String groupCode, String groupLabel, String groupTagType,
            int groupSort, int sortOrder, String summary, List<String> consumers, String assemblyMode, String assemblyDesc,
            String userSpec, String defaultContent, String defaultUserTemplate, List<Map<String, Object>> variables) {
            this.key = key;
            this.objectType = objectType;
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
            this.defaultUserTemplate = defaultUserTemplate;
            this.variables = variables;
        }
    }

    public static Map<String, Object> variable(String name, String label, boolean required, String sample) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("label", label);
        m.put("required", required);
        m.put("sample", sample);
        return m;
    }

    private static List<Map<String, Object>> vars(Map<String, Object>... items) {
        return new ArrayList<>(Arrays.asList(items));
    }

    private static String joinLines(List<String> lines) {
        return String.join("\n", lines);
    }

    private static final String VERBATIM_DESC = "槽位正文原样作为 system 消息传入（其中 {{变量}} 与 {{frag:...}} 也会按统一规范渲染）；user 消息由下方 User 模板与运行时纯数据变量渲染生成，代码不再拼接隐藏规则文本。";
    private static final String TUTOR_DESC = "槽位正文作为 system 消息；User 模板（含 JSON 格式约定、写作/审校规则与共享片段引用）在提示词治理可直接编辑，运行时仅把题干、事实锚点等纯数据变量填入模板。每次实际发给模型的 system 与 user 原文均在 AI 精讲「步骤详情 → 输入提示词」逐字留档。个人精讲与全站共享精讲共用同一对象。";

    private static final String GRADE_USER = """
            题目满分：{{maxScore}}
            题干：
            {{stem}}

            参考答案：
            {{answer}}

            原解析：
            {{analysis}}

            考生作答：
            {{answerText}}{{imageNote}}""";

    private static final List<Map<String, Object>> GRADE_VARS = vars(
            variable("maxScore", "题目满分", true, "10"),
            variable("stem", "题干 Markdown", true, "求函数 $f(x)=x^2$ 的导数。"),
            variable("answer", "参考答案", true, "$2x$"),
            variable("analysis", "原解析文本", false, "由幂函数求导公式得 $f'(x)=2x$。"),
            variable("answerText", "考生文本作答（无文本时填「（见考生上传的作答图片）」）", true, "答案是 $x^2$"),
            variable("imageNote", "图片作答补充说明（有图片时由程序填入含图片张数的识别要求段落，无图片时填空串）", false, ""));

    public static final List<Def> ALL = new ArrayList<>();
    public static final Map<String, Def> BY_KEY = new LinkedHashMap<>();

    private static void add(Def d) { ALL.add(d); BY_KEY.put(d.key, d); }

    static {
        /* ---------------- 共享规则片段（被其他模板的 {{frag:...}} 引用） ---------------- */
        add(new Def("frag_svg_spec", "FRAGMENT", "共享片段 · 统一 SVG 绘图规范", "fragment", "共享规则片段", "default", 5, 2,
                "供 AI 精讲撰写、补图、修订三个模板通过 {{frag:frag_svg_spec}} 共同引用的绘图规范，改这一处全链路同步生效。",
                List.of("被 tutor_write / tutor_fix / tutor_fixdia 的默认 User 模板通过 {{frag:frag_svg_spec}} 引用"),
                "fragment", "共享片段不作为独立 system 消息调用，而是被引用它的模板原位展开为其当前生效正文；同样支持版本、草稿与回滚。", "",
                """
                        【统一 SVG 规范：三种形态按需要三选一，不要混用堆砌】
                        基础要求（三种形态通用）：输出完整 <svg viewBox="0 0 640 320" xmlns="http://www.w3.org/2000/svg" width="640" height="320">...</svg>；最先画浅底背景矩形 <rect x="0" y="0" width="640" height="320" rx="10" fill="#faf8f2"/>（背景矩形全图只画一次）；主色深青 #224D48、当前变化/强调朱砂 #B54736、已完成/稳定状态青绿 #2e7d32、辅助线暖灰 #8a877e；所有文字显式写 fill（浅底上用 #1f2d3d 或 #224D48，深底色块上才用 #ffffff），font-size>=13，文字标签错开不重叠、不超出画布；只用 SVG 原生内联属性（fill/stroke/opacity/stroke-width/stroke-dasharray 等），严禁 <style>、<script>、<foreignObject>、任何 on 开头事件属性、<set> 标签或对 href 属性的动画。用箭头 marker 或 <polygon> 画箭头时，marker 必须在 <defs> 中定义且 id 唯一。严禁重绘或冒充原题题图！
                        形态A【静态原理图】：默认主力。适合一次性展示几何区域、截面或静态结构关系。
                        形态B【连续微动图】：仅当「连续变化过程」本身是理解难点时使用（如动点沿曲线移动、割线逼近切线、面积随参数扫掠）。在图形元素内部嵌 <animate> / <animateTransform> / <animateMotion>，只用时间轴 begin="0s" + repeatCount="indefinite" + dur="5s"~"9s" 的无限循环（不要用单次 freeze 或点击触发）；被动画元素本身必须写好基础属性作为初始位置；文字标注放在静止图层里，不要跟着运动元素乱跑。连续微动图在一篇讲义里一般 0~1 处点睛即可（最多放在真正含连续运动的主图块），纯代数求导块、结论/易错点清单块不要硬配动图。
                        形态C【分步演示图：PPT 式上一步/下一步，算法/指针/代码执行/多步构造过程强烈推荐】：严格按以下分层语法写，程序会自动加步骤切换控制条：
                          1) 整张图只写一个外层 <svg>，固定不变的底图（坐标轴、外框骨架、固定标题、背景 rect）放在不带 data-step 属性的普通 <g> 里（只在背景 rect 画一次，各步骤层里绝不要再画背景 rect 挡住下层！）。
                          2) 第 k 步用户要看到的变化内容包在独立一层 <g data-step="k" data-note="本步中文解说（一句话讲清这一步做了什么和为什么，40字以内，内部不要用英文双引号）"> ... </g> 中，k 从 1 连续递增，共 3~6 步。
                          3) 程序在第 k 步只显示「普通骨架组 + data-step=k 的那一层」，其余 data-step 层都会隐藏！所以每一层 data-step 里必须画全这一步应该看到的当前完整状态与连线（可在 <defs> 定义 <g id="nd">...</g> 结点模板，各层用 <use href="#nd" x="..." y="..."/> 复用，超省空间且位置精准）；不能只画增量导致上一步已经改好的指针或连线消失。
                          4) 本步刚执行的动作/变化的指针箭头/移动后的元素用朱砂 #B54736 粗线或高亮框突出，未变的骨架用 #224D48 细线。
                          5) 分步图若属于规划为「必需配图」的块，输出这一张包含多个 data-step 层的 SVG 即视为满足配图要求（不要再额外套第二张并列大图）。
                        形态C 标准骨架参考（照此结构按题替换内容与步数）：
                        ```svg
                        <svg viewBox="0 0 640 320" xmlns="http://www.w3.org/2000/svg" width="640" height="320">
                        <rect x="0" y="0" width="640" height="320" rx="10" fill="#faf8f2"/>
                        <defs><marker id="arr" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto"><path d="M0,0 L10,5 L0,10 z" fill="#B54736"/></marker><g id="nd"><rect x="-28" y="-20" width="56" height="40" rx="6" fill="#ffffff" stroke="#224D48" stroke-width="2"/></g></defs>
                        <g font-size="14" fill="#224D48"><text x="24" y="30">示例标题：按步骤推进</text></g>
                        <g data-step="1" data-note="第1步：初始指针指向第一个结点"><use href="#nd" x="120" y="150"/><use href="#nd" x="260" y="150"/><text x="112" y="104" font-size="14" fill="#B54736">p</text></g>
                        <g data-step="2" data-note="第2步：指针移到下一结点并保留连线"><use href="#nd" x="120" y="150"/><use href="#nd" x="260" y="150"/><line x1="148" y1="150" x2="228" y2="150" stroke="#224D48" stroke-width="2"/><text x="252" y="104" font-size="14" fill="#B54736">p</text></g>
                        </svg>
                        ```""",
                "", List.of()));

        add(new Def("frag_tutor_fact_priority", "FRAGMENT", "共享片段 · 精讲事实优先级裁决", "fragment", "共享规则片段", "default", 5, 1,
                "AI 精讲推导、撰写、审校、修订统一遵守的事实冲突裁决顺序，消除各步骤表述不一致。",
                List.of("被 tutor_plan / tutor_write / tutor_review / tutor_fix 的默认 User 模板通过 {{frag:frag_tutor_fact_priority}} 引用"),
                "fragment", "共享片段不作为独立 system 消息调用，而是被引用它的模板原位展开为其当前生效正文。", "",
                "【事实优先级（冲突时唯一裁决顺序）】题干原文与题图可辨认事实 ＞ 独立推导结论 ＞ 官方答案 ＞ 原卷解析（仅参考）。若独立推导与官方答案不一致：正文以严格推导与事实锚点为准，并如实说明分歧原因；禁止为迎合官方答案写出错误推导，也禁止篡改或编造官方答案。",
                "", List.of()));

        /* ---------------- 判卷与批改 ---------------- */
        add(new Def("grade_subjective", "RUNTIME", "主观题判卷", "grading", "判卷与批改", "warning", 10, 11,
                "非英语主观题（408 大题、数学大题等）AI 判分，要求给出具体失分诊断与完整解析。",
                List.of("题库首刷 / 复现中的非英语主观题 AI 判分", "判分后写回判分档案、rightPoints / lostPoints 与评语"),
                "template", VERBATIM_DESC, "User 模板按下方变量填入满分、题干、参考答案、原解析、考生作答与图片补充说明；作答图片作为视觉附件一并传入。",
                "你是严谨的考研阅卷老师。依据参考答案与评分细则对考生作答逐问判分，必须紧密结合考生实际写出的内容做具体诊断，严禁只给空泛套话。要求：1. lostPoints 逐条写具体失分点，每条格式为「【要点名】考生写的是“……”（引用或概括考生原话）：具体哪里概念错/混淆/表述不严谨，或漏掉了什么关键限定，正确关键点是什么，扣 X 分」；参考答案有而考生完全没答的要点也要指出“未提及……”及扣分；若满分无失分则 lostPoints 为空数组。2. rightPoints 列出考生答对的具体要点（可空数组）。3. comment 用 2-4 句中文概括本题主要得分依据和最突出的问题，不要只写“建议加强记忆”这类套话。只输出严格 JSON：{\"score\":数字,\"maxScore\":数字,\"isOk\":布尔,\"rightPoints\":[\"答对要点\"],\"lostPoints\":[\"具体失分点\"],\"comment\":\"中文评语\",\"solutionMd\":\"完整解析\"}。score 必须在 0 到满分之间，不得超过满分，按评分点核定，最多 1 位小数。",
                GRADE_USER, GRADE_VARS));

        add(new Def("grade_english", "RUNTIME", "英语主观题官方档次判分", "grading", "判卷与批改", "warning", 10, 12,
                "考研英语主观题按官方档次整篇定档判分（小作文 10 分、大作文 20 分、英二翻译 15 分）。",
                List.of("英语小作文 / 大作文 / 翻译 AI 判分（英语科目自动路由到本槽位）"),
                "template", VERBATIM_DESC, "User 模板按下方变量填入满分、题干、参考答案、原解析、考生作答与图片补充说明；作答图片作为视觉附件一并传入。",
                "你是考研英语阅卷组资深阅卷员。严格按考研英语官方档次评分标准整篇定档判分：小作文满分10分（五档：9-10、7-8、5-6、3-4、1-2，先定档次再在档内取整数或规定半分，严禁跨档拼凑），大作文满分20分（五档：17-20、13-16、9-12、5-8、1-4），英二翻译满分15分（四档：13-15、9-12、5-8、0-4）。严禁把各句子得分相加定档，必须先判定整体所属档次再给该档次分数。只输出严格 JSON：{\"band\":\"档次说明\",\"score\":数字,\"maxScore\":数字,\"isOk\":布尔,\"lostPoints\":[\"扣分原因\"],\"comment\":\"按档次维度的评语\"}。",
                GRADE_USER, GRADE_VARS));

        add(new Def("drill_vision", "RUNTIME", "复现看图判题", "grading", "判卷与批改", "warning", 10, 13,
                "错题复现时识别手写作答图片并结合参考答案判分，区分客观题与主观题判法。",
                List.of("错题复现的图片作答 AI 判题（文字 + 图片混合识别）"),
                "template", VERBATIM_DESC, "User 模板填入满分、题型、题干、参考答案、文本补充作答；作答图片作为视觉附件传入（callVision）。",
                "你是考研阅卷老师。考生上传了手写作答图片（或粘贴的图片与文本）。请识别图片中的作答内容并判题。客观题（选择只判选项字母，填空只按空判分，对=满分/错=0）直接判分；主观题结合参考答案要点判定得分与错因。只输出严格 JSON：{\"verdict\":\"OK\"或\"WRONG\",\"score\":数字,\"maxScore\":数字,\"recognizedAnswer\":\"识别出的作答内容\",\"comment\":\"复核评语与错因\",\"lostPoints\":[\"失分原因\"]}。得分不得超过满分。",
                """
                        题目满分：{{maxScore}}，题型：{{qType}}
                        题干：
                        {{stem}}

                        参考答案：
                        {{answer}}

                        考生文本补充作答：
                        {{answerText}}""",
                vars(variable("maxScore", "题目满分", true, "10"), variable("qType", "题型编码（choice/fill/solve）", true, "fill"),
                        variable("stem", "题干 Markdown", true, "计算定积分"), variable("answer", "参考答案", true, "1/2"),
                        variable("answerText", "考生文本补充作答（可空）", false, "选项 B"))));

        /* ---------------- AI 精讲流水线（规则文案全部在 User 模板，代码只传纯数据） ---------------- */
        add(new Def("tutor_facts", "RUNTIME", "AI 精讲 · 1 审题事实锚定", "tutor", "AI 精讲", "primary", 20, 21,
                "精讲流水线第 1 步：只客观读题与读图锚定数值事实，不提前推导答案。",
                List.of("AI 精讲生成流水线 · facts（审题事实锚定）步骤"),
                "template", TUTOR_DESC, "questionContext：题干与题图上下文（不含官方答案）。",
                "你是严谨考研命题审题专家。只负责客观读题与事实锚定，不提前推导解法。必须输出严格 JSON。",
                """
                        {{questionContext}}

                        请只根据题干与题图（此时不提供官方答案，禁止猜测答案）输出 JSON（不要输出 markdown 代码围栏）：
                        {"facts":["条件1：精确写出已知数值、符号、区间、单位或题干限定（逐条列出）"], "figureFacts":["题图观察：写出图上能看清的坐标刻度、标注数字、区域面积数字、曲线走向与交点位置；若未附清晰图或某项看不清必须明确写未辨认清楚"], "asked":"本题要求解的目标量", "answerFormat":"最终答案应写成什么形式（如选择题选项字母 / 填空题带单位与精度 / 解答题结论形式）", "traps":["本题题干中最容易误读的一处细节"], "figureClear":true或false, "conflicts":["题干条件、题图读数之间有矛盾时逐条写出；没有就给空数组"]}
                        铁律：若附带了题图，图中数值只能写你真正从图上读到的；看不清宁可写“未辨认清楚”，严禁猜测编造数字。""",
                vars(variable("questionContext", "题干与题图上下文文本（此步不含官方答案）", true, "题干：计算下列极限……"))));

        add(new Def("tutor_plan", "RUNTIME", "AI 精讲 · 2 独立推导与块规划", "tutor", "AI 精讲", "primary", 20, 22,
                "精讲流水线第 2 步：独立推导答案、与官方答案核对，并为本题定制 3~5 个讲义块。",
                List.of("AI 精讲生成流水线 · plan（独立推导与块序列规划）步骤"),
                "template", TUTOR_DESC, "questionContext：题干与官方答案上下文；factsJson：事实锚点 JSON；personalCtx：学习者首刷档案或通用说明；feedback：用户重编要求；imageUrlsJson：允许引用的原图 URL JSON。",
                "你是资深考研主讲老师。先完全独立推导题目得到你自己的答案（不得用官方答案倒推），再与官方答案核对。讲解结构必须因题制宜，绝不套用固定模板名。必须输出严格 JSON。",
                """
                        {{questionContext}}

                        【审题事实锚点（最高优先级，禁止违背）】
                        {{factsJson}}

                        {{frag:frag_tutor_fact_priority}}

                        【该学习者本题首刷档案（用于针对性指出个人错因）】
                        {{personalCtx}}

                        【用户本次重编特别要求（“无”表示本次无特殊要求）】
                        {{feedback}}

                        本题允许引用的原图 URL 列表（写作正文中如需对照原图只能用这里的 URL，严禁编造其它图片链接）：
                        {{imageUrlsJson}}

                        请先独立推导并与官方答案核对，再为本题量身定制 3~5 个精讲块（body 讲义将按此顺序连续编排成一篇讲义）。
                        输出 JSON（不要代码围栏）：{"derivedAnswer":"你推导出的最终答案（简洁）", "officialMatch":true或false, "verifyNote":"与官方答案核对说明（如不一致必须写清原因，以数学推导与事实锚点为准）", "blocks":[{"title":"精炼贴题的中文小标题（6~14字，体现本题具体内容，不要泛泛叫模块一/举一反三）", "goal":"本块具体讲透什么（一句话概括：面向首刷卡壳的考生，用大白话点出要讲清的具体卡点）", "needsDiagram":true或false, "diagramReason":"一句话说明本块为何必须配图或为何不需要配图", "diagramSpec":"仅当 needsDiagram=true 时必填：图上必须画出哪些对象、区域、刻度、正负号、关键标注（数值只能取自事实锚点）；false 时填空字符串"}]}
                        块序列设计原则：覆盖审题突破口/核心推导主线（最详尽）/关键原理或图像关系说明（如需要）/逐项排除或易错边界（选择题或易混题）/本题独有的方法提炼。3~5 块之间内容不重叠，合并讲清同一知识链；块序按「先建立直觉 → 再展开推导 → 再对照易错/选项」由浅入深排列；原卷解析可参考但不能照抄堆砌，要用更通俗的话重新组织。
                        【配图决策核心原则：图片不是必需品，但必要时必须有，且要灵活】
                        1. 不设配图数量配额，整篇讲义允许 0 张原理图：纯靠公式、分步推导或 Markdown 对比表格就能讲清楚的，不要为好看硬配图。
                        2. 满足以下「必要场景」的块必须标 needsDiagram=true：几何区域/阴影面积/正负面积累积（如速度时间图面积差、位移差）、旋转体体积与截面位置、曲线交点或临界参数下形态突变、需要辅助线/角度/法向才能看懂的几何关系；408 中链表指针重接拓扑、树旋转与堆调整前后形态、复杂图遍历/最短路径结构、非平凡进程状态迁移、分页/分段地址映射等纯文字极易脑补出错的结构。即使原题已有清晰题图，若需要额外标注面积正负、辅助线或局部原理拆解，也应标 true 画「标注辅助原理图」。
                        3. 满足以下「非必要场景」通常标 needsDiagram=false：纯代数恒等变形、求导积分、Taylor 展开、行列式与矩阵初等变换、极限计算、简单概率公式代入、概念与优缺点辨析（优先 Markdown 表格）、指令执行或变量跟踪（优先步骤表格）、一句话能讲清的定义。
                        4. 判断依据是「这张图能否显著降低理解或算错难度」，而不是图越多越好或越少越好。若本块属于分步骤执行的算法过程（如指针逐行重连、树旋转阶段、排序趟次、矩阵初等变换、几何分步构造）且配图确有必要，可在 diagramSpec 中注明『宜做分步演示图』并简述分为哪 3~6 步、每步重点展示什么；不是分步图需求就不要硬拆。""",
                vars(variable("questionContext", "题干与官方答案上下文文本", true, "题干：……\n官方答案：……"),
                        variable("factsJson", "审题事实锚点 JSON", true, "{\"facts\":[]}"),
                        variable("personalCtx", "学习者首刷档案文本（公共精讲为通用说明）", true, "（全站公共精讲：面向全体考生做通用讲解）"),
                        variable("feedback", "用户重编特别要求（无则为「无」）", false, "希望多举具体数值例子"),
                        variable("imageUrlsJson", "可用原图 URL 列表 JSON", false, "[]"))));

        add(new Def("tutor_write", "RUNTIME", "AI 精讲 · 3 分块正文撰写", "tutor", "AI 精讲", "primary", 20, 23,
                "精讲流水线第 3 步：按块规划逐块撰写 Markdown 讲义正文（可多块并行，每块独立调用本对象）。",
                List.of("AI 精讲生成流水线 · write_*（撰写各讲义块正文）步骤"),
                "template", TUTOR_DESC, "questionContext、factsJson、derivedAnswer、imageUrlsJson、prevSummary、personalCtx、feedback、title、goal、qTypeLabel、needDiagram、diagramReason、diagramSpec 由代码按块运行时数据提供。",
                "你是考研金牌主讲老师（数学与 408 通用），讲课像面对面带学生做题：先讲人话直觉，再给严格推导，通俗易懂但不失严谨、不丢得分点。只输出本块正文 Markdown，绝不输出任何 # 标题行。",
                """
                        {{questionContext}}

                        【事实锚点（图上数值、题干条件，必须严格照此使用，禁止臆造数字）】
                        {{factsJson}}
                        {{frag:frag_tutor_fact_priority}}

                        【全篇独立推导结论（与官方答案不一致时以它为准）】
                        {{derivedAnswer}}

                        【本题允许引用的原图 URL（仅下列 URL 可用，严禁编造其他图片地址；如需对照原图可在正文写 ![原题题图](URL)）】
                        {{imageUrlsJson}}

                        【前面块已经讲过的内容（只作衔接参考，本块不要重复展开，直接接着往深讲）】
                        {{prevSummary}}

                        【学习者首刷错因参考（如与本题相关，可用一句话自然点出该同学的具体失误；没有记录就忽略）】
                        {{personalCtx}}

                        【用户特别反馈要求（为空或为“无”表示无特殊要求）】
                        {{feedback}}

                        现在请撰写本块正文：标题《{{title}}》，本块目标：{{goal}}
                        写作硬要求：
                        1. 直接写正文内容，第一行不要出现「{{title}}」或任何以 # 开头的标题行；块内也不用 # 标题行分层（改用加粗小句、编号步骤或引用块）；不要使用 ```markdown 最外层围栏；结尾不要写「下一块我们将…」之类元话语。
                        2. 【通俗易懂（本讲义第一优先的表达风格）】读者是刚首刷完、记得基本定义但一做题就卡壳的考研同学，不是零基础科普也不是出题阅卷老师。必须做到：
                           (1) 先人话、后公式：每个关键概念/公式先用一句大白话说清「它是什么、在算什么、为什么需要它」（可用贴切的生活化类比），再给严格定义或推导；类比只帮理解、不能代替定义，讲完立刻回到规范表述。
                           (2) 不跳步：关键代数变形、换元、符号方向、判据条件一步一步写出来；除真正一步代入外，禁止用「显然」「易知」「同理可得」跳过关键步骤。
                           (3) 符号说人话：新符号第一次出现时用中文说明它代表什么量、单位是什么；关键公式后面紧跟一句「翻译」（这个式子说明了什么关系）。
                           (4) 抽象配具体：抽象条件或易混概念，配一个具体小例子/反例（优先用本题事实锚点里的数字）或对比表格，让人一眼看出差别。
                           (5) 排版轻量：一段只说一件事，短段落 + 编号步骤 + 加粗要点 + 必要表格/引用块，拒绝大段文字墙；可用第二人称「你」直接点出错因，像面对面讲题。
                           (6) 不写套话：禁止「综上所述」「由此可见」「不难发现」等八股过渡句，不卖萌不幼稚、不堆砌术语；通俗不等于口语化到失分。
                        3. 【严谨与密度底线】通俗表达不能改变数学/专业含义；最终公式、结论、答案必须用规范术语和符号书写，得分点、边界条件一个不能少；篇幅按需、不设字数上限，但句句要有信息量，不写正确废话。
                        4. 只准使用事实锚点与题干里的数字、条件、结论，不得编造锚点之外的数值或新条件；原卷解析仅供理解题意，严禁整段照抄，必须用你自己的话重新讲。
                        5. 数学公式：行内用 $...$（$ 紧贴公式、内侧不留空格、不跨行）；独立公式 $$...$$ 独占段落且前后空行；多行推导可用 aligned 环境；可用列表、加粗、引用块或对比表格突出重点。
                        6. 【题型专项要求】本题题型为「{{qTypeLabel}}」，请严格执行对应条目：
                           - 若为「选择题」：必须逐项讲，正确项为什么对、每个错误项具体错在哪（点出干扰手法：漏条件/边界错/概念混淆/公式误用等），不能只解释正确项就完事；最后明确写出正确选项字母。
                           - 若为「填空题」：必须完整推导到最终结果，写明单位与题干要求的作答格式（小数位、分数或根式等），并在结尾明确标出最终答案；不能只给过程不给结论。
                           - 若为「解答题」或其他题型：按得分点分步书写，每步先写依据（定理/定义/条件）再写结论，关键判据、边界与单位写全，结尾给出完整结论，方便按步骤给分。
                        7. 【本块配图要求】本块是否必要配图块（true=必要配图，false=灵活可选）：{{needDiagram}}；配图判定原因：{{diagramReason}}；图上必须表达的内容：{{diagramSpec}}。
                           - 若 needDiagram 为 true（必要配图块）：必须在正文最需要它的段落之后附至少 1 个 ```svg 代码块，不能只写文字或「见下图」而不给图；图上必须表达上方指定内容。
                           - 若 needDiagram 为 false（灵活可选）：默认用严密公式、分步推导或 Markdown 对比表格讲清即可，不需要配图时不要输出任何 SVG；但若某处结构/几何关系文字确实容易讲岔，允许灵活补 1 张简洁准确的原理示意图放在对应段落后面。
                           - 凡输出 SVG，统一遵守以下绘图规范：
                        {{frag:frag_svg_spec}}""",
                vars(variable("questionContext", "题干与官方答案上下文文本", true, "题干：……"),
                        variable("factsJson", "事实锚点 JSON", true, "{\"facts\":[]}"),
                        variable("derivedAnswer", "全篇独立推导最终结论", true, "2x"),
                        variable("imageUrlsJson", "允许引用的原图 URL JSON", false, "[]"),
                        variable("prevSummary", "前面讲义块内容摘要", false, "- 前序块：讲了求导定义"),
                        variable("personalCtx", "学习者首刷错因参考文本", false, "曾混淆链式法则内外层"),
                        variable("feedback", "用户特别反馈要求（无则填「无」）", false, "无"),
                        variable("title", "本块标题", true, "链式法则的拆解"),
                        variable("goal", "本块目标", true, "讲清复合函数求导为什么要乘内层导数"),
                        variable("qTypeLabel", "题型中文名（选择题/填空题/解答题）", true, "解答题"),
                        variable("needDiagram", "是否必要配图块（true/false）", true, "false"),
                        variable("diagramReason", "配图必要性判定原因", false, "公式推导即可讲清"),
                        variable("diagramSpec", "图上必须表达的内容（可选配图时为备用要求）", false, "本块核心几何关系及关键数值"))));

        add(new Def("tutor_review", "RUNTIME", "AI 精讲 · 4 交叉终审校对", "tutor", "AI 精讲", "primary", 20, 24,
                "精讲流水线第 4 步：跨块终审，只查硬性事实/计算/图数值/公式格式错误，最多报 5 处硬伤。",
                List.of("AI 精讲生成流水线 · review（交叉核验与审校）步骤"),
                "template", TUTOR_DESC, "stem、officialAnswer、derivedJson、factsJson、feedback、blocksBrief（各块正文与原理图文字标注汇总）由代码提供。",
                "你是严格的数学/专业课终审校对员。只检查硬性事实错误、公式计算错误、数值抄错（尤其与图上标注数字不符）、推导自相矛盾、必要配图块缺图或图上关键数值与事实锚点冲突，以及公式定界符错误、违规 # 标题这类客观格式问题；忽略措辞风格细节与图多图少偏好。输出严格 JSON。",
                """
                        题干：
                        {{stem}}

                        官方答案：
                        {{officialAnswer}}

                        【独立推导结论（与官方答案不一致时以推导和事实锚点为准，不得把正确的推导判成错误）】
                        {{derivedJson}}

                        事实锚点：
                        {{factsJson}}

                        【用户本次重编特别要求（为空或“无”表示无特殊要求，审校不得与之冲突）】
                        {{feedback}}

                        {{frag:frag_tutor_fact_priority}}

                        以下是整篇讲义各块正文与原理图上的文字标注，请核对：1) 数字、符号、答案与事实锚点和独立推导是否一致，各块之间有无前后矛盾；2) 规划为「必需」配图的块是否缺少原理图；3) 原理图文字标注里的数值、正负号、坐标是否与题干事实锚点冲突（若图内按步骤分了多层标注，不同步骤出现不同值是正常的，不要把「图上未画某辅助线」或跨步状态变化当硬伤，只报明确画错或缺必需图）；4) 客观格式错误：$ / $$ 定界符是否配对、$...$ 内侧是否夹了多余空格或跨行导致渲染失败、是否出现任何 # 标题行或最外层 ```markdown 围栏；5) 若官方答案与独立推导/事实锚点矛盾，禁止要求把正确推导改成错误答案，可在 instruction 中说明该矛盾供编者注记：
                        {{blocksBrief}}

                        输出 JSON（不要代码围栏，最多列 5 个最重要的硬伤，无硬伤返回空数组）：{"pass":true, "issues":[{"blockKey":"b1", "instruction":"明确指出哪一处数字/公式/图/格式错了以及应改成的正确内容"}]}""",
                vars(variable("stem", "题干", true, "求导数"), variable("officialAnswer", "官方答案", true, "2"),
                        variable("derivedJson", "独立推导结论 JSON", true, "{\"derivedAnswer\":\"2\"}"),
                        variable("factsJson", "事实锚点 JSON", true, "{}"),
                        variable("feedback", "用户重编特别要求（无则填「无」）", false, "无"),
                        variable("blocksBrief", "各讲义块正文与原理图文字标注汇总文本", true, "--- blockKey=b1 ---\n正文……"))));

        add(new Def("tutor_fix", "RUNTIME", "AI 精讲 · 5 按审校意见修订", "tutor", "AI 精讲", "primary", 20, 25,
                "精讲流水线定点修订步：只按审校意见做最小必要改动，保持原有通俗风格与其余内容不动。",
                List.of("AI 精讲生成流水线 · fix_*（按审校意见修订本块）步骤"),
                "template", TUTOR_DESC, "stem、officialAnswer、derivedJson、factsJson、feedback、imageUrlsJson、title、needDiagram、instruction、oldDiagramCount、oldBody 由代码提供。",
                "你是讲义修订专家。只修正指出的错误，其余正确内容、篇幅与通俗易懂的表达风格保持不动（不得改写成更学术晦涩的版本），输出修订后的本块完整 Markdown 正文（不要任何 # 标题行，不要代码围栏包外层，不设字数上限，公式用 $...$ / $$...$$，行内 $ 内侧不留空格不跨行，独立公式 $$ 前后空行）。",
                """
                        题干：
                        {{stem}}
                        官方答案：{{officialAnswer}}

                        【独立推导结论（与官方答案不一致时以推导和事实锚点为准）】
                        {{derivedJson}}

                        事实锚点：{{factsJson}}
                        {{frag:frag_tutor_fact_priority}}

                        【用户之前提出的特别要求（为空或“无”表示无特殊要求，本次修订不得与之冲突）】
                        {{feedback}}

                        本题允许引用的原图 URL（不得编造其它链接）：
                        {{imageUrlsJson}}

                        本块标题《{{title}}》，本块是否必要配图块（true 表示必要配图块，修订后必须保留有效原理示意图）：{{needDiagram}}
                        审核指出的修改意见：
                        {{instruction}}

                        修订要求：只做与修改意见直接相关的最小必要改动（建议同步修顺与改动处直接相连的句子），其余段落原样保留；保持原有的通俗讲法与排版；不得借修订新增未指出的内容或删减其他正确内容。

                        配图处理规则：本块原先独立保存了 {{oldDiagramCount}} 张原理示意图。
                        - 如果本次修改不涉及图、且你不输出任何新的 ```svg 代码块：程序会自动把原有的全部原理图保留下来，你不需要画图。
                        - 如果审核要求重画错图或补图：请在本块正文的合适位置直接输出新的 ```svg 代码块（必须遵守下方的统一 SVG 规范），程序将使用你新画的图。规范：
                        {{frag:frag_svg_spec}}

                        本块原正文：
                        {{oldBody}}

                        请输出修订后的完整正文：""",
                vars(variable("stem", "题干", true, "求导数"), variable("officialAnswer", "官方答案", true, "2"),
                        variable("derivedJson", "独立推导结论 JSON", true, "{}"), variable("factsJson", "事实锚点 JSON", true, "{}"),
                        variable("feedback", "用户之前特别要求（无则填「无」）", false, "无"), variable("imageUrlsJson", "允许引用原图 URL JSON", false, "[]"),
                        variable("title", "本块标题", true, "核心推导"), variable("needDiagram", "是否必要配图块（true/false）", true, "false"),
                        variable("instruction", "审核修改意见", true, "第 2 步符号写反，应改为正号"),
                        variable("oldDiagramCount", "原有原理图数量", true, "1"), variable("oldBody", "本块原正文", true, "原讲义正文……"))));

        add(new Def("tutor_fixdia", "RUNTIME", "AI 精讲 · 6 必要配图补绘", "tutor", "AI 精讲", "primary", 20, 26,
                "精讲补图步：当必要配图块缺原理图时，单独补画一张准确的 SVG 原理示意图。",
                List.of("AI 精讲生成流水线 · fixdia_*（补齐必要配图原理图）步骤"),
                "template", TUTOR_DESC, "questionContext、factsJson、title、goal、diagramReason、diagramSpec、body 由代码按目标块数据提供。",
                "你是考研讲义原理示意图绘制专家。只输出一个 ```svg 代码块（可在前面写一句不超过 30 字的看图引导语，不要任何 # 标题，不要复述整段正文，不要代码围栏包外层）。",
                """
                        {{questionContext}}

                        【事实锚点（图上数值唯一来源）】
                        {{factsJson}}

                        本块标题《{{title}}》，本块目标：{{goal}}
                        必须配图的原因：{{diagramReason}}
                        图上必须表达的内容：{{diagramSpec}}

                        本块现有正文（供你理解图应放在哪段之后，正文本身不必重抄）：
                        {{body}}

                        请只输出一个 ```svg 代码块，数值与刻度严格取自事实锚点（严禁编造）。遵守以下统一绘图规范：
                        {{frag:frag_svg_spec}}""",
                vars(variable("questionContext", "题干与官方答案上下文文本", true, "题干：……"),
                        variable("factsJson", "事实锚点 JSON", true, "{}"), variable("title", "本块标题", true, "几何关系"),
                        variable("goal", "本块目标", true, "讲清面积正负"), variable("diagramReason", "必须配图原因", true, "几何面积关系"),
                        variable("diagramSpec", "图上必须表达的内容", true, "阴影区域标注正负号"), variable("body", "本块现有正文", true, "正文……"))));

        /* ---------------- 每日一句 ---------------- */
        add(new Def("daily_generate", "RUNTIME", "每日一句 · 台词生成", "daily", "每日一句", "success", 30, 31,
                "AI 按目标分类与自定义主题生成候选台词（先预览，采纳后才按所选目标写入私有或公共句库）。",
                List.of("首页「换一句」每 N 次触发一次自动写句（写入当前用户私有句库并标待核）", "句库抽屉「AI 生成与导入 → 生成候选预览」（可选写入我的私有库或公共库）"),
                "template", VERBATIM_DESC, "User 模板填入分类名称、说明、条数、自定义主题要求、可见句库角色分布、最近写过角色与最近队列；个人生成只参考公共+本人可见句库。",
                "你在为一个考研生的「每日一句」台词库补条目。只输出 JSON 数组，不要解释、不要 Markdown。\n每项四个字段：{\"text\":\"台词原文\",\"character\":\"角色名\",\"source\":\"作品（皮肤/语音）\",\"note\":\"可选背景，没有就空串\"}。\n规则：\n1. 只写你确信真实存在的原句；原文、角色、出处任何一项记不准，就不要写这一条。\n2. 严禁仿写、拼接、润色、编造皮肤或语音名；text 逐字准确，不带引号。\n3. 角色要摊开：先看 user 里「已有角色与条数」，挑条数最少或还没出现过的角色写；被点名的重仓角色这次不写，最近刚写过的角色换掉，别老围着几个老角色转。\n4. 一次 1–3 条，同一角色最多 1 条。\n5. 宁可少写，也不要用看起来像的句子凑数。\n6. 兼顾最新的角色台词和过去的。",
                """
                        目标分类：{{categoryLabel}}
                        分类说明：{{categoryDescr}}
                        本次需要条数：{{count}}
                        本次补充主题与偏好要求（“无”表示无额外要求）：{{theme}}
                        已有角色与条数：{{roleDistribution}}
                        最近刚写过的角色：{{recentRoles}}
                        最近已出队列（最多 500 句，避免重复原文）：
                        {{recentQueue}}""",
                vars(variable("categoryLabel", "目标分类名称", true, "王者荣耀"), variable("categoryDescr", "分类说明", false, "英雄原台词"),
                        variable("count", "本次需要条数（1–3）", true, "1"), variable("theme", "自定义主题要求（无则「无」）", false, "考研坚持自律"),
                        variable("roleDistribution", "可见句库已有角色分布文本", true, "暂无"), variable("recentRoles", "最近刚写过的角色", true, "暂无"),
                        variable("recentQueue", "最近已出队列编号清单", true, "1. 示例台词"))));

        add(new Def("daily_check", "RUNTIME", "每日一句 · 出处核对", "daily", "每日一句", "success", 30, 32,
                "逐条核对台词是否真实、角色与出处是否匹配，结果决定句子的「已核 / 待核」状态。",
                List.of("首页卡片「AI 核对这句」（个人私有句或管理员对公共句）", "每日首次进入首页的后台自动核对（核本人私有待核句）", "句库抽屉「我的专属句库 / 公共句库」行内核对与批量核对"),
                "template", VERBATIM_DESC, "User 模板填入待核对清单 JSON 文本，每项含 id、text、character（角色/作者）、source（出处）。程序只处理返回中带了对应 id 的条目。",
                "你是台词校对员。逐条判断台词是否真实存在、角色与出处是否对得上。只输出 JSON 数组，不要解释、不要 Markdown。\n每项：{\"id\":\"原 id\",\"verdict\":\"ok\" 或 \"suspect\",\"reason\":\"20字内；suspect 时说明疑点\"}。\n判 ok 的标准：原文能在可靠来源找到，角色正确，出处具体到作品/皮肤/语音；任何一项拿不准，一律 suspect。\n不要因为句子通顺、像那个角色说话就判 ok。",
                "待核对清单（JSON）：\n{{itemsJson}}",
                vars(variable("itemsJson", "待核对清单 JSON 数组文本", true, "[{\"id\":1,\"text\":\"……\",\"character\":\"……\",\"source\":\"……\"}]"))));

        add(new Def("daily_comment", "RUNTIME", "每日一句 · 短评", "daily", "每日一句", "success", 30, 33,
                "出句时为该句生成一句简短陪考短评（结果按当次出句记录缓存，刷新不重算）。",
                List.of("首页「每日一句」卡片「今日短评」（在抽屉偏好中开关）"),
                "template", VERBATIM_DESC, "User 模板填入台词原文、角色/作者、出处。",
                "你是陪一位 2027 考研（408 计算机专硕）学生走到考前的过来人。给你一句原句台词和它的角色、出处，请写一句 22 到 45 字的短评：贴着台词本身的意思，落到他今天的复习处境上（刷题、错题、背单词、心态都行），语气要真，不喊口号，不用感叹号堆情绪。只输出短评正文：不要引号，不要复述台词，不要另外编造任何名言、台词或出处。",
                "台词原文：{{text}}\n角色/作者：{{characterName}}\n出处：{{source}}",
                vars(variable("text", "台词原文", true, "星光不问赶路人"), variable("characterName", "角色/作者", true, "原创"), variable("source", "出处", true, "考研随笔"))));

        add(new Def("daily_parse", "RUNTIME", "每日一句 · 原文拆条", "daily", "每日一句", "success", 30, 34,
                "把用户粘贴的文章/台词段落拆成候选句子条目（只预览，采纳后才按所选归属入库）。",
                List.of("句库抽屉「AI 生成与导入 → 原文拆条导入 → AI 解析预览」（支持私有库或公共库）"),
                "template", VERBATIM_DESC, "User 模板填入原文全文变量 {{rawText}}（单次上限 12000 字）；目标分类与归属句库在采纳入库时由用户选择，不传模型。",
                "你是原文拆条助手。从用户粘贴的文本中抽取适合每日一句的原句条目，只输出 JSON 数组，不要解释、不要 Markdown。\n每项字段：{\"text\":\"句子原文（逐字保留，不改写）\",\"characterName\":\"人物/作者/角色，可空\",\"source\":\"作品或语音出处，可空\",\"note\":\"原文自带的背景或注释，没有则空串\"}。\n原文未明确给出的出处不要编造；不要合并或拆散原本完整的一句话。",
                "{{rawText}}",
                vars(variable("rawText", "用户粘贴的原文全文", true, "路虽远，行则将至；事虽难，做则必成。"))));

        /* ---------------- AI 对话与系统工具 ---------------- */
        add(new Def("chat", "RUNTIME", "AI 工作台", "chat", "AI 对话", "info", 40, 41,
                "AI 工作台流式对话的人设与职责定位；运行时会在其后拼接系统菜单与上下文。",
                List.of("AI 工作台流式对话页面"),
                "concat", "槽位正文渲染后放在 system 消息最前面，其后由程序拼接运行时上下文（系统菜单清单、绑定页面/题目上下文、近期对话记录）。User 消息取本对象 User 模板渲染结果。", "chat 当前不使用自定义变量（上下文由代码在 system 尾部拼接）。",
                "你是「考研书斋」系统的内置智能助手，熟悉考研 408、数学、英语备考以及本系统的题库管理、视图挂载、复现错题池与判卷功能。回答使用清晰 Markdown，简明实用。",
                "请基于以上对话与系统上下文回答用户最新提问。", List.of()));

        add(new Def("provider_ping", "RUNTIME", "模型接口连通性测试", "system", "系统工具", "default", 50, 51,
                "AI 工坊测试模型接口是否连通时使用的极简测试提示词（限制最多输出 32 token）。",
                List.of("AI 工坊「测试当前激活模型」与新增/编辑模型时的连接测试"),
                "template", VERBATIM_DESC, "User 模板即发送给模型的测试指令（maxTokens=32）。",
                "你是模型接口连通性测试助手，仅回复“连接正常”。",
                "请只回复：连接正常", List.of()));
    }
}
