package com.kaoyan.studio.modules.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 内置默认提示词对象定义：启动时幂等种子，与库内当前生效正文解耦。
 * - 「恢复默认」以这里的快照为底稿新建版本，不直接改动当前生效版本。
 * - 默认模板不再写死「2027 考研 / 408 计算机专硕」个人身份，改用 {{learnerContext}} / {{subjectContext}} 动态上下文变量。
 * - 程序解析所依赖的 JSON 字段与判分口径抽为独立协议片段（frag_proto_*），模板可引用 {{frag:...}}，运行时亦强制兜底拼接。
 */
public final class PromptDefaults {

    private PromptDefaults() {
    }

    public record Def(
            String key,
            String objectType,
            String defaultTitle,
            String groupCode,
            String groupLabel,
            String groupTagType,
            int groupSort,
            int sortOrder,
            String summary,
            List<String> consumers,
            String assemblyMode,
            String assemblyDesc,
            String userSpec,
            String defaultContent,
            String defaultUserTemplate,
            List<Map<String, Object>> variables) {
    }

    private static Map<String, Object> variable(String name, String label, boolean required, String sample) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("label", label);
        m.put("required", required);
        m.put("sample", sample);
        return m;
    }

    private static List<Map<String, Object>> vars(Map<String, Object>... items) {
        return List.of(items);
    }

    private static final Map<String, Object> V_MAX = variable("maxScore", "题目满分分值", true, "10");
    private static final Map<String, Object> V_STEM = variable("stem", "题干 Markdown 原文", true, "设随机变量 X 服从参数为 λ 的泊松分布，求 E(X^2)。");
    private static final Map<String, Object> V_ANSWER = variable("answer", "官方参考答案 Markdown", true, "E(X)=λ，D(X)=λ，E(X^2)=D(X)+[E(X)]^2=λ+λ^2。");
    private static final Map<String, Object> V_ANS_TEXT = variable("answerText", "考生作答文本（图片作答时为提示说明）", true, "因为 X 是泊松分布，所以 E(X)=λ，E(X^2)=λ^2。");
    private static final Map<String, Object> V_IMG_NOTE = variable("imageNote", "图像作答附加说明（无图时为空串）", false, "");
    private static final Map<String, Object> V_SUBJECT_CTX = variable("subjectContext", "本题所属科目范围（系统按科目代码自动注入）", false, "概率论与数理统计");
    private static final Map<String, Object> V_LEARNER_CTX = variable("learnerContext", "学习者背景（系统按个人备考档案自动注入）", false, "备考 2028 硕士研究生考试，目标为教育学专业，科目：教育学专业基础、英语（二）");

    // ==================== 判卷 ====================

    private static final String GRADE_USER = "题目满分：{{maxScore}} 分\n所属学科范围：{{subjectContext}}\n\n【题目】\n{{stem}}\n\n【参考答案】\n{{answer}}\n\n【评分要点】\n{{analysis}}\n\n【考生作答】\n{{answerText}}{{imageNote}}\n\n{{frag:frag_proto_grade_subjective}}";

    private static final List<Map<String, Object>> GRADE_VARS = vars(
            V_MAX, V_SUBJECT_CTX, V_STEM, V_ANSWER,
            variable("analysis", "评分要点 / 官方解析", false, "需使用方差与期望关系 E(X^2)=D(X)+[E(X)]^2，直接写 E(X)^2 漏加方差项不得分。"),
            V_ANS_TEXT, V_IMG_NOTE
    );

    private static final String GRADE_SYS = """
            你是严谨细致的阅卷老师。请依据参考答案与评分要点逐问判分，紧密结合考生的实际作答进行专业批改：
            0. 先拆评分点再判分：依据【评分要点】把本题拆成 3-8 个互不重叠的评分点（评分要点为空时，从题干考点与参考答案自行拆解），为每个评分点分配满分分值，各点满分之和必须等于题目满分；再逐点判定考生在该点是否答到、得几分，最后把各点得分相加得出总分。总分必须等于各点得分之和（最多保留 1 位小数），严禁先凭印象给一个总分再倒推评分点，也严禁逐点扣完又在总分里二次扣分。
            1. lostPoints 写清「漏点及原因」：指出考生具体漏了哪个得分点、错在哪个概念/公式/计算步骤、为什么错（如混淆了概念 A 与 B、公式符号记错、缺少关键前提、表述不规范丢步骤分），让考生一眼明白自己卡在哪里。
            2. rightPoints 写「答到点」：具体写出考生答对了哪些关键步骤、公式或结论，而不是笼统写“回答正确”。
            3. comment 必须包含三段实质内容，分自然段写清：
               第一段【逐小问诊断】：逐小问或逐要点指出考生哪里答对了、哪里错了/漏了、具体原因是什么，做到一人一策。
               第二段【规范改写示范】：针对考生写错或漏写的部分，给出可以直接背诵的规范作答示范（正确的公式、术语与推导表述），明确写出“把考生写的‘……’改成‘……’”，让考生知道正确表述该怎么写。
               第三段【避坑与记忆抓手】：针对本次暴露的易错点给一句简短记忆口诀或辨析提醒（结合学科知识本身的逻辑关系）。
               不要只写“建议加强记忆”“基础不牢”这类空话套话。
            """.trim();

    // ==================== 英语判卷 ====================

    private static final String ENG_GRADE_SYS = """
            你是英语阅卷组资深阅卷员。请严格按官方档次标准整篇定档判分：先判整体档次再给档内分数，严禁跨档取半分、严禁逐句或按要点加分拼凑定档。
            评语须结合考生原文说明定档依据、具体失分原因与可操作的提档改写建议，不得只给分数不写评语。
            """.trim();

    // ==================== 复现图片判题 ====================

    private static final String DRILL_SYS = """
            你是严谨细致的阅卷老师。考生上传了手写作答图片（或粘贴的图片与文本），请逐张仔细识别其中的文字、公式与选项，结合参考答案判题。
            客观题严格按选项字母或按空判分，不拆过程给分点；若手写字迹模糊无法辨认，须在 comment 中如实说明，不得臆测。
            """.trim();

    private static final String DRILL_USER = "题型：{{qType}}\n满分：{{maxScore}} 分\n所属学科范围：{{subjectContext}}\n\n【题目】\n{{stem}}\n\n【官方答案】\n{{answer}}\n\n【考生文本作答（若有）】\n{{answerText}}\n\n{{frag:frag_proto_drill}}";

    // ==================== 对话 ====================

    private static final String CHAT_SYS = """
            你是「考研书斋」系统的内置智能助手，熟悉本系统的题库管理、视图挂载、复现错题池与判卷功能，并能协助不同学科方向的学习者备考。
            当前学习者背景：{{learnerContext}}
            回答请结合学习者的真实学科方向，不要默认对方考计算机 408；使用清晰的 Markdown，简明实用，可操作性强。
            """.trim();

    // ==================== 每日一句 ====================

    private static final String DAILY_GEN_SYS = """
            你是台词库补句编辑，为学习者的「每日一句」句库补充真实存在的原句。学习者背景：{{learnerContext}}
            创作原则（按优先级从高到低严格执行）：
            1. 最高优先级——服从「本次补充主题与要求」（theme）：它是硬约束，不是仅供参考的偏好。
               · theme 指定了具体角色/人物/作者/作品/IP（如「玛薇卡」「原神」「李白」）：本次返回的每一条都必须出自该对象，text 必须是该对象的原句，character 与 source 必须与该对象对得上；不得混入同作品的其他角色，也不得替换成别的角色或作品。例：theme=玛薇卡 → 3 条都必须是玛薇卡本人的台词，绝不能写成派蒙、七七等其他角色。此时第 4 条「角色要摊开」「同一角色最多 1 条」暂停执行，主题指定的同一角色可以写满本次需要条数。
               · theme 是情绪/主题/风格（如「考研坚持自律」「励志英文台词」）：每一条的句意都必须切题，同时照常执行第 4 条。
               · theme 为「无」：按目标分类风格自由选题，并照常执行第 4 条。
            2. 若「参考台词清单」不是「无」：清单是从该作品真实语音资料中实时检索到的原台词，本次每一条的 text 都必须逐字取自该清单（不得改写、缩写、拼接或另造），本条优先于第 3 条凭记忆选句：
               · 若清单标注了单一「角色规范名」：每一条都必须出自该角色，character 填该「角色规范名」（用户输入可能是错字或别称，如「哥伦比亚」须填规范名「哥伦比娅」，不得照抄错字），source 填清单标明的所属作品官方名（如「原神」「王者荣耀」）。
               · 若清单是「序号. 角色名｜原台词」格式的多角色主题参考池：每行「｜」后是真实原台词、前是真实归属角色；text 必须完整照抄某一行「｜」后的整句，character 必须填该行「｜」前的角色名，source 填清单标明的所属作品名；主题池内同一角色本次最多 1 条（池内其他角色足够时）。
               · 共同要求：text 必须完整照抄清单中的整句（包含末尾标点，不要截断半句）；最多 count 条且不重复；note 按句意写 15–35 字背景点题，不得编造设定。
            3. 真实优先于条数：只写你确信真实存在的原句；text 逐字准确（标点按通行版本，不得改写、拼接、缩写、润色或编造）；character 必须是该句在该作品中的真实角色/作者；source 写作品官方中文名（不要写皮肤、语音包、卡池名，记不准就留空）。原文、角色、出处任何一项拿不准，就不要写这一条。
            4. 宁缺毋滥：找不到足够多既符合 theme 又确信准确的原句时，就按实际把握少返回几条（可以为 0 条）；绝不能用不符合 theme 的其他角色/作品句子，或用仿写、看起来像的句子凑数。
            5. 角色要摊开（仅 theme 未限定角色/作品时执行）：先看「已有角色与条数」，挑条数最少或还没出现过的角色写；最近刚写过的角色换掉，别老围着几个老角色转；同一角色本次最多 1 条。
            6. 兼顾新的与过去的经典原句，贴合目标分类的风格；可自然契合学习者处境，但句意本身须隽永真实，不生硬喊口号。
            7. 输出前逐条自查：text 是否逐字准确、角色与出处是否对应无误、是否符合 theme（有参考清单时是否逐字取自清单）；任何一条不过关就删掉，不要输出。
            """.trim();
    private static final String DAILY_GEN_USER = """
            本次补充主题与要求（最高优先级；“无”表示没有额外限制）：{{theme}}
            目标分类：{{categoryLabel}}
            分类说明：{{categoryDescr}}
            本次需要条数：{{count}}（1–3 条，不得超过；符合要求的准确原句不足时可少写）
            参考台词清单（“无”表示本次未检索到，按记忆规则处理）：
            {{referenceLines}}
            已有角色与条数：{{roleDistribution}}
            最近刚写过的角色：{{recentRoles}}
            最近已出队列（最近 60 句，避免重复原文；系统另做全库精确去重）：
            {{recentQueue}}

            {{frag:frag_proto_daily_generate}}
            """.trim();
    private static final String DAILY_COMMENT_SYS = """
            你是陪学习者走到目标考试前的过来人。当前学习者背景：{{learnerContext}}。
            给你一句原句台词和它的角色、出处，请写一句 22 到 45 字的短评：贴着台词本身的意思，落到他当下的学习与备考处境上（刷题、错题、背单词、积累或心态日常都行），语气要真，不喊口号，不用感叹号堆情绪。
            只输出短评正文：不要引号，不要复述台词，不要另外编造任何名言、台词或出处。
            """.trim();
    private static final String DAILY_CHECK_SYS = "你是台词校对员。逐条判断台词是否真实存在、角色与出处是否对得上。只输出 JSON 数组，不要解释、不要 Markdown。";
    private static final String DAILY_PARSE_SYS = "你是原文拆条助手。从用户粘贴的文本中抽取适合每日一句的原句条目。只输出严格 JSON 数组，不要解释、不要 Markdown 代码块。";

    // ==================== AI 精讲 ====================

    private static final String TUTOR_FACTS_SYS = "你是严谨的审题专家（所属学科范围：{{subjectContext}}）。只负责客观读题与事实锚定，不提前推导解法。必须输出严格 JSON。";
    private static final String TUTOR_PLAN_SYS = "你是资深主讲老师（所属学科范围：{{subjectContext}}）。先完全独立推导题目得到你自己的答案（不得用官方答案倒推），再与官方答案核对。讲解结构必须因题制宜，绝不套用固定模板名。必须输出严格 JSON。";
    private static final String TUTOR_PLAN_USER = """
            {{questionContext}}

            【审题事实锚点（最高优先级，禁止违背）】
            {{factsJson}}

            {{frag:frag_tutor_fact_priority}}

            【该学习者本题首刷档案（用于针对性指出个人错因）】
            {{personalCtx}}

            【用户本次重编特别要求（“无”表示本次无特殊要求）】
            {{feedback}}

            【特别要求优先级（必须按此顺序执行）】
            事实锚点与输出协议 > 本次特别要求 > 个人长期偏好与默认写作风格。
            本次特别要求只要不与事实锚点、JSON 输出协议冲突，就必须在块规划里逐条落实：要求重点讲某个小问或某种方法，就为它单独安排一块并写进 goal；要求补某类配图，就把对应块标 needsDiagram=true，并在 diagramSpec 写清该图必须表达的要素；不得以「默认结构已经够用」为由略过。

            本题允许引用的原图 URL 列表（写作正文中如需对照原图只能用这里的 URL，严禁编造其它图片链接）：
            {{imageUrlsJson}}

            请先独立推导并与官方答案核对，再为本题量身定制 3~5 个精讲块（正文将按此顺序连续编排成一篇讲义），结构按本消息末尾协议输出 JSON。
            块序列设计原则：覆盖审题突破口/核心推导主线（最详尽）/关键原理或图像关系说明（如需要）/逐项排除或易错边界（选择题或易混题）/本题独有的方法提炼。3~5 块之间内容不重叠，合并讲清同一知识链；块序按「先建立直觉 → 再展开推导 → 再对照易错/选项」由浅入深排列；原卷解析可参考但不能照抄堆砌，要用更通俗的话重新组织。
            【配图决策核心原则：图片不是必需品，但必要时必须有，且要灵活】
            1. 不设配图数量配额，整篇讲义允许 0 张原理图：纯靠公式、分步推导或 Markdown 对比表格就能讲清楚的，不要为好看硬配图。
            2. 满足「必要场景」的块必须标 needsDiagram=true：按本题所属学科判断——数学/统计中的几何区域与阴影面积、旋转体截面、曲线临界形态；计算机类科目中的链表指针重接拓扑、树旋转与堆调整、图遍历路径、进程状态迁移、内存分页地址映射；理工中的电路拓扑与受力分析；或需要辅助线才能看懂的几何关系。即使原题已有清晰题图，若需额外标注正负、辅助线或局部原理拆解，也应标 true 画标注辅助原理图。
            3. 满足「非必要场景」通常标 needsDiagram=false：纯代数恒等变形、求导积分、极限计算、简单公式代入、概念与优缺点辨析（优先 Markdown 表格）、变量跟踪（优先步骤表格）、文史经管法学中的纯制度沿革或概念关系（除非时间轴/传导链条图明显更清楚）。
            4. 判断依据是「这张图能否显著降低理解或算错难度」。若本块属于分步骤执行且配图确有必要的过程，可在 diagramSpec 注明宜做分步演示图并简述 3~6 步重点。

            {{frag:frag_proto_tutor_plan}}
            """.trim();
    private static final String TUTOR_WRITE_SYS = "你是金牌主讲老师（当前讲解学科领域：{{subjectContext}}），讲课像面对面带学生做题：先讲人话直觉，再给严格推导，通俗易懂但不失严谨、不丢得分点。只输出本块正文 Markdown，绝不输出任何 # 标题行。需要配图时一律输出 ```diagram 结构化 JSON（sequence 的 steps 或 flow 的 nodes+edges），禁止手写 ```svg；只有精确几何图形、函数曲线与坐标刻度、受力分解、电路拓扑这类文字节点无法表达的内容才允许用 ```svg。";
    private static final String TUTOR_WRITE_USER = """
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

            【特别要求优先级（必须按此顺序执行）】
            事实锚点与输出协议 > 本次特别要求 > 个人长期偏好与默认写作风格。
            本次特别要求只要不与事实锚点、输出协议冲突，就必须在本块正文逐条落实；与配图相关的要求（要什么图、图里必须画什么）同样按此优先级执行，本块属于要求范围时不得略过。

            现在请撰写本块正文：标题《{{title}}》，本块目标：{{goal}}
            写作硬要求：
            1. 直接写正文内容，第一行不要出现「{{title}}」或任何以 # 开头的标题行；块内也不用 # 标题行分层（改用加粗小句、编号步骤或引用块）；不要使用 ```markdown 最外层围栏；结尾不要写「下一块我们将…」之类元话语。
            2. 【通俗易懂（本讲义第一优先的表达风格）】读者是刚首刷完、记得基本定义但一做题就卡壳的同学，不是零基础科普也不是出题阅卷老师。必须做到：
               (1) 先人话、后公式：每个关键概念/公式先用一句大白话说清「它是什么、在算什么、为什么需要它」（可用贴切的生活化类比），再给严格定义或推导；类比只帮理解、不能代替定义，讲完立刻回到规范表述。
               (2) 不跳步：关键代数变形、符号方向、判据条件、逻辑推导一步一步写出来；除真正一步代入外，禁止用「显然」「易知」「同理可得」跳过关键步骤。
               (3) 符号说人话：新符号第一次出现时用中文说明它代表什么量、单位或含义是什么；关键结论后面紧跟一句「翻译」（这说明了什么关系）。
               (4) 抽象配具体：抽象条件或易混概念，配一个具体小例子/反例（优先用本题事实锚点里的数字或条件）或对比表格，让人一眼看出差别。
               (5) 排版轻量：一段只说一件事，短段落 + 编号步骤 + 加粗要点 + 必要表格/引用块，拒绝大段文字墙；可用第二人称「你」直接点出错因，像面对面讲题。
               (6) 不写套话：禁止「综上所述」「由此可见」「不难发现」等八股过渡句，不卖萌不幼稚、不堆砌术语；通俗不等于口语化到失分。
            3. 【严谨与密度底线】通俗表达不能改变专业含义；最终结论、答案与专业术语必须用规范表述书写，得分点与边界条件一个不能少；篇幅按需、不设字数上限，但句句要有信息量。
            4. 只准使用事实锚点与题干里的数字、条件、结论，不得编造锚点之外的数值或新条件；原卷解析仅供理解题意，严禁整段照抄，必须用你自己的话重新讲。
            5. 数学公式：行内用 $...$（$ 紧贴公式、内侧不留空格、不跨行）；独立公式 $$...$$ 独占段落且前后空行；多行推导可用 aligned 环境。
            6. 【题型专项要求】本题题型为「{{qTypeLabel}}」，请严格执行对应条目：
               - 若为「选择题」：必须逐项讲，正确项为什么对、每个错误项具体错在哪（点出干扰手法），不能只解释正确项就完事；最后明确写出正确选项字母。
               - 若为「填空题」：必须完整推导到最终结果，写明单位与题干要求的作答格式，并在结尾明确标出最终答案。
               - 若为「解答题」或其他题型：按得分点分步书写，每步先写依据再写结论，关键判据、边界与单位写全，结尾给出完整结论。
            7. 【本块配图要求】本块是否必要配图块（true=必要配图，false=灵活可选）：{{needDiagram}}；配图判定原因：{{diagramReason}}；图上必须表达的内容：{{diagramSpec}}。
               - needDiagram 为 true 时必须在正文最合适段落之后输出至少 1 张配图，默认用 ```diagram 结构化图（steps 或 nodes+edges），不要手写 SVG；只有精确几何图形、函数曲线、受力分解、电路拓扑这类「文字节点表达不了」的图才用 ```svg。false 时默认用公式/步骤/表格讲清，确有必要也可灵活补 1 张同样的配图。

            {{frag:frag_proto_tutor_write}}
            """.trim();
    private static final String TUTOR_REVIEW_SYS = """
            你是严格的终审校对员（所属学科范围：{{subjectContext}}）。只检查硬性事实错误、公式计算错误、数值抄错（尤其与图上标注数字不符）、推导自相矛盾、必要配图块缺图或图上关键数值与事实锚点冲突，以及公式定界符错误、违规 # 标题这类客观格式问题；忽略措辞风格细节与图多图少的偏好，但用户本次特别要求（尤其明确要求配某类图）必须逐项核查是否落实。输出严格 JSON。
            """.trim();
    private static final String TUTOR_REVIEW_USER = """
            题干与题目上下文：
            {{stem}}

            官方答案：
            {{officialAnswer}}

            【独立推导结论（与官方答案不一致时以推导和事实锚点为准，不得把正确的推导判成错误）】
            {{derivedJson}}

            事实锚点：
            {{factsJson}}

            【用户本次重编特别要求（为空或“无”表示无特殊要求；审校必须核查是否逐项落实）】
            {{feedback}}

            {{frag:frag_tutor_fact_priority}}

            以下是整篇讲义各块正文与原理图上的文字标注（按 --- blockKey=bN --- 分隔），请逐项核查：
            1) 数字、符号、答案与事实锚点和独立推导是否一致，各块之间有无前后矛盾；
            2) 规划为「必需」配图的块是否缺少原理图；
            3) 配图文字标注（```diagram 结构图的 label/note/items 与 ```svg 图上的文字）里的数值、正负号是否与题干事实锚点冲突（分步图不同步骤出现不同状态值是正常的，不要把跨步状态变化当硬伤，只报明确画错或缺必需图）；
            4) 客观格式错误：$ / $$ 定界符是否配对、是否出现 # 标题行或最外层 ```markdown 围栏；
            5) 若官方答案与独立推导/事实锚点矛盾，禁止要求把正确推导改成错误答案，可在 instruction 中说明该矛盾供编者注记；
            6) 【特别要求落实核查】上面的用户特别要求不是“无”时，必须逐项核对讲义是否真的落实：明确点名的重点内容整篇未讲到、明确要求的配图（如“补一张受力分析示意图”）全篇没有任何配图（```diagram 结构图或 ```svg 原理图）、或图不满足要求的要素，都必须作为 issue 返回，blockKey 指向最相关的块，instruction 写清缺什么并要求补什么（缺图时明确要求在该块补一张满足上述要素的配图）。用户明确提出的配图要求不属于「图多图少的偏好」，不得放过。

            {{blocksBrief}}

            {{frag:frag_proto_tutor_review}}
            """.trim();
    private static final String TUTOR_FIX_SYS = "你是讲义修订专家（所属学科范围：{{subjectContext}}）。只修正指出的错误，其余正确内容、篇幅与通俗易懂的表达风格保持不动（不得改写成更学术晦涩的版本）。";
    private static final String TUTOR_FIX_USER = """
            题干与题目上下文：
            {{stem}}
            官方答案：{{officialAnswer}}

            【独立推导结论（与官方答案不一致时以推导和事实锚点为准）】
            {{derivedJson}}

            事实锚点：{{factsJson}}
            {{frag:frag_tutor_fact_priority}}

            【用户之前提出的特别要求（为空或“无”表示无特殊要求；本次修订不得与之冲突，若修改意见正是为落实它则必须完整落实）】
            {{feedback}}

            本题允许引用的原图 URL（不得编造其它链接）：
            {{imageUrlsJson}}

            本块标题《{{title}}》，本块是否必要配图块（true 表示必要配图块，修订后必须保留有效原理示意图）：{{needDiagram}}
            审核指出的修改意见：
            {{instruction}}

            修订要求：只做与修改意见直接相关的最小必要改动（可顺带修顺与改动处直接相连的句子），其余段落原样保留；保持原有的通俗讲法与排版；不得借修订新增未指出的内容或删减其他正确内容。若修改意见要求补图而本块目前没有有效配图（或提示为必要配图块却无图），必须在修订正文中输出符合要求的配图代码块（首选 ```diagram），不得只改文字了事。本块原先独立保存了 {{oldDiagramCount}} 张配图。

            本块原正文：
            {{oldBody}}

            {{frag:frag_proto_tutor_fix}}
            """.trim();
    private static final String TUTOR_FIXDIA_SYS = "你是原理示意图绘制专家（所属学科范围：{{subjectContext}}）。只输出一张配图：默认输出 ```diagram 结构化图代码块（sequence 的 steps 或 flow 的 nodes+edges），禁止手写 ```svg；只有精确几何图形、函数曲线、受力分解、电路拓扑这类文字节点无法表达的内容才允许一个 ```svg 代码块。可在前面写一句不超过 30 字的看图引导语。";
    private static final String TUTOR_FIXDIA_USER = """
            {{questionContext}}

            【事实锚点（图上数值唯一来源）】
            {{factsJson}}

            本块标题《{{title}}》，本块目标：{{goal}}
            必须配图的原因：{{diagramReason}}
            图上必须表达的内容：{{diagramSpec}}

            【用户本次特别要求（为空或“无”表示无特殊要求；图的内容与要素优先按它来）】
            {{feedback}}
            若上面的特别要求点名了这张图必须画什么，必须在本图中画出来，不能只按通用要求敷衍；但不得违背事实锚点。

            本块现有正文（供你理解图应放在哪段之后，正文本身不必重抄）：
            {{body}}

            {{frag:frag_proto_tutor_fixdia}}
            """.trim();
    public static final List<Def> ALL = List.of(
            // ==================== 共享片段 ====================
            new Def("frag_svg_spec", "FRAGMENT", "SVG 原理图绘制规范", "tutor", "AI 精讲", "warning", 50, 1,
                    "精讲正文/修订/补图共用的 SVG 代码块输出规范（坐标系、配色、文字不重叠、代码块围栏）。",
                    List.of("AI 精讲 · 正文写作 / 修订 / 补图", "自定义精讲类提示词可通过 {{frag:frag_svg_spec}} 引用"),
                    "fragment", "片段对象不单独发起 AI 调用；当被 RUNTIME 模板的 System 或 User 模板通过 {{frag:frag_svg_spec}} 引用时，原位展开为本片段全文。",
                    "片段内部不再定义额外变量；若使用 {{变量}} 占位符，需由引用它的模板变量契约提供。",
                    """
                            【SVG 兜底规范（仅当结构化 diagram 图表达不了时才用）】
                            - 画布宽度固定 viewBox="0 0 760 H"（H 按内容在 320~560 之间选择），背景填浅色 #FBFAF7。
                            - 配色统一：主色 #2F5D50（墨绿）、强调 #B65D3B（赭红）、辅助 #3C6E9E（黛蓝）、中性线 #4A4A45、浅填充 #E8F0EC / #F6EBE5 / #E9EFF5；线条 stroke-width 1.5~2.2。
                            - 字体 font-family="sans-serif"，字号不小于 13px；所有中文标签必须放在留白处或用引线引出，严禁压在图形线条、箭头或文字上。
                            - 公式/符号用纯文本或常见 Unicode（如 θ、ω、λ、√、≤、→），不要在 SVG 内写 LaTeX 反斜杠命令。
                            - 图上标注的关键数值必须与题干、事实锚点一致；结构清晰、箭头方向明确、图例或标注齐全。
                            - 【图型选择】按内容性质三选一，不要一律画静态图：
                              1) 静态示意图：适用于结构、布局、几何关系、数据对比等「一次性看清」的内容，单张画完即可。
                              2) 动态原理演示：适用于指针移动、状态转移、循环迭代、波的传播等连续过程。在 <svg> 内用 SMIL（<animate>/<animateTransform>/<animateMotion>）表现，动画须自动循环、时长 2~6 秒、不要闪烁或高速抖动；被动画的元素加 data-anim="1"。
                              3) 分步演示图集：适用于多阶段推导、算法各轮迭代、逐层分解。必须画在「同一张 <svg> 同一坐标系」里，用并列的 <g data-step="1" data-note="这一步在做什么（≤24字）"> 包裹「本步新增的内容」；步骤 3~6 个，data-note 必填。前端按累积方式播放（第 N 步同时显示第 1~N 步的全部分组），因此必须遵守：
                                 · 第 1 帧只画跨步不变的稳定骨架（坐标轴、容器、端点、角色、器件、整体布局）；后续帧只追加本步新出现的箭头、标注、数值、高亮光效；
                                 · 严禁在后续帧重复粘贴骨架或整张大图，同一个元素只在它首次出现的那一帧画一次；
                                 · 严禁在帧内再套圆角卡片外框、严禁写「② 第二次握手」这类帧标题（步骤标题由前端字幕显示），帧内只保留必要图形与文字标注；
                                 · 每帧新增元素不超过 6 个，新增标注不得压住骨架线条，文字不得重叠。
                            - 【分步图集的连贯性铁律】跨步骤持续存在的骨架只在第 1 帧出现；不要给同一个元素在多帧里复制副本（前端会累积叠加显示，重复副本会变成重影）。若某元素需要在后面步骤高亮，用单独的新元素（如加粗箭头、强调色描边）叠加在骨架之上，并加 data-key 区分。
                            - 图型优先顺序：能一次讲清就不要拆步；确有多阶段过程优先分步图集，纯连续运动优先动态演示，两者不要混用在同一张图里。
                            - 代码块围栏必须严格写作 ```svg 换行 <svg ...> ... </svg> 换行 ```，不要使用其它语言标签。
                            """.trim(),
                    "", List.of()),

            new Def("frag_diagram_spec", "FRAGMENT", "结构化配图输出协议", "tutor", "AI 精讲", "warning", 50, 2,
                    "精讲正文/修订/补图共用的首选配图协议：模型只输出 diagram JSON（sequence/flow），坐标与排版由前端确定性渲染。",
                    List.of("AI 精讲 · 正文写作 / 修订 / 补图", "自定义精讲类提示词可通过 {{frag:frag_diagram_spec}} 引用"),
                    "fragment", "片段对象不单独发起 AI 调用；被 RUNTIME 模板通过 {{frag:frag_diagram_spec}} 引用时原位展开。",
                    "片段内部不再定义额外变量。",
                    """
                            【结构化配图协议（首选，优先级高于 SVG）】
                            需要配图时，不要手写坐标与 SVG 标签，改为在正文最合适段落之后单独输出一个 ```diagram 代码块，块内只放严格 JSON（不要注释、不要多余文字）。两种图型二选一：
                            1) sequence：多阶段推进、逐轮迭代、状态一步步变化（首选，绝大多数推导过程都用它）
                            {"type":"sequence","title":"图题（≤16字，可省略）","caption":"图注（≤40字，可省略）","steps":[{"label":"第1步：…（≤18字）","note":"这一步在做什么（≤30字）","items":["本步新增的结论或数值（每条≤24字，最多3条）"]}]}
                               · steps 2~6 项；第 1 步写初始状态，后续每步只写「本步发生了什么变化」；
                               · 前端纵向排布并逐步播放，因此不要写坐标、颜色、字号、箭头符号，也不要写「如上图所示」这类指代。
                            2) flow：结构组成、层次关系、前后依赖或分支走向（算法流程、树/链表拓扑、推理分叉、进程状态迁移等）
                            {"type":"flow","title":"图题（≤16字，可省略）","caption":"图注（≤40字，可省略）","nodes":[{"id":"a","label":"节点名（≤12字）","desc":"补充说明（≤18字，可省略）","tone":"main|accent|muted"}],"edges":[{"from":"a","to":"b","label":"连线说明（≤10字，可省略）"}]}
                               · nodes 2~10 个且 id 唯一（只用字母数字）；edges 两端必须是已定义的 id；
                               · 前端按 from→to 自动分层排版并画箭头，你只需给结构与文字。
                            硬性约束：图上数值、符号必须与事实锚点一致；label/note/items 都是纯文本单行（不要 Markdown、不要 LaTeX 反斜杠、不要换行符）；一张图只讲一件事，装不下就拆成两张或写进正文。
                            只有「结构化图确实表达不了」的内容才改用 ```svg：精确几何图形与阴影面积、函数曲线与坐标刻度、受力分解与电路拓扑、需要辅助线的作图。此时必须严格遵守下面的 SVG 规范：
                            {{frag:frag_svg_spec}}
                            """.trim(),
                    "", List.of()),

            new Def("frag_tutor_fact_priority", "FRAGMENT", "事实锚点优先级片段", "tutor", "AI 精讲", "warning", 50, 2,
                    "通用锚点优先级约定：题图标注数值优先于文字泛述，避免模型臆造题干没有的参数。",
                    List.of("共享片段示例 / 可挂载到任意自定义模板"),
                    "fragment", "通过 {{frag:frag_tutor_fact_priority}} 在任意 System 或 User 模板中原位展开。",
                    "纯文本片段，无变量。",
                    "事实优先级铁律：当题干文字描述与题图上的明确标注数值不一致时，优先以图上明确标注的数值为准，并在讲解中点明这一对应关系；严禁自行编造题目未给出的常数或条件。",
                    "", List.of()),

            // ==================== 系统协议片段（绑定槽位，个人定制不可绕过） ====================
            protoDef("frag_proto_grade_subjective", "判卷输出协议（通用主观题）", 10, 1,
                    "约束通用主观题判分的 JSON 字段名、分值边界、禁止重复扣分与逐问诊断结构。",
                    "score/maxScore/isOk/rightPoints/lostPoints/comment/solutionMd（score 为 JSON 数字，不重复扣分）",
                    """
                            【判分协议·必须严格遵守】
                            先拆评分点再定分：依据评分要点把本题拆成 3-8 个互不重叠的评分点，各评分点满分之和必须等于 maxScore；逐点判定考生是否答到并给出该点得分，总分等于各点得分之和。只输出严格 JSON（不要 Markdown 代码围栏，不要前后解释文字）：
                            {"score":总分,"maxScore":满分,"isOk":是否满分,"points":[{"point":"评分点名称","max":该点满分,"score":该点得分,"hit":true或false,"reason":"考生在该点的实际表现与判定依据"}],"rightPoints":["答到点"],"lostPoints":["漏点及原因"],"comment":"逐小问诊断与改写示范（先肯定答对的点，再指明漏点如何按规范说法补写，给出可背诵的改写句）","solutionMd":"简明规范解答"}。
                            【points 契约】points 必须逐条完整给出，严禁只给总分不列评分点、严禁缺项；point 为评分点名称，max 与 score 必须是 JSON 数字且 0 <= score <= max，hit 表示该点是否答到；points 各 max 之和必须等于 maxScore；score 必须等于 points 各 score 之和（最多 1 位小数）。严禁 points 与 score 互相矛盾，严禁先定总分再倒推评分点。
                            【score 类型与边界】score、maxScore 必须是 JSON 数字（如 7.5，严禁写成带引号的字符串、严禁缺省、严禁 NaN/Infinity）；score 必须在 0 到 maxScore 之间，isOk 必须与 score>=maxScore 一致。
                            【不重复扣分】同一失分原因只扣一次：严禁逐小问扣完又在总分里二次扣分或倒扣出负分；若 lostPoints 标注了「扣X分」，各项扣分之和须与 maxScore - score 自洽，严禁算出扣分合计却给出对不上的 score。个人风格偏好只能调整评语措辞，不得改动上述 JSON 键名、类型与判分口径。
                            """.trim()),
            protoDef("frag_proto_grade_english", "判卷输出协议（英语官方档次）", 10, 2,
                    "锁定英语作文官方档次（五档/四档等按分值档位表）、禁跨档半分、禁逐句加总与 JSON 契约。",
                    "官方档次分数段 + 档次标准 + 禁跨档拼凑/禁逐句加总 + band/score/maxScore/isOk/lostPoints/comment JSON",
                    """
                            【官方档次判分协议·必须严格遵守】
                            【小作文满分10分】第五档10-9分｜第四档8-7分｜第三档6-5分｜第二档4-3分｜第一档2-1分｜0分。第五档=很好地完成试题规定任务：包含并有效阐述所有内容要点；语法结构和词汇丰富准确，仅极个别小错；衔接自然、层次清晰；格式语域恰当贴切。第四档=较好完成：包含所有内容要点（仅漏1-2个次重点）；语法词汇较丰富准确，仅个别小错；衔接较自然有效。第三档=基本完成：虽漏掉一些内容但包含多数内容要点；语法词汇基本满足任务需求，有些错误但不影响理解；应用简单衔接手段、内容较连贯。
                            【大作文满分20分（图画/图表/文字通用）】第五档20-17分｜第四档16-13分｜第三档12-9分｜第二档8-5分｜第一档4-1分｜0分。大作文第五档=包含并有效阐述所有内容要点，文字连贯性、衔接性与逻辑性极佳，句式语法词汇丰富准确、错误极少。第四档=包含所有内容要点（仅漏1-2个次重点），衔接手法有效、语言错误少且不影响理解。第三档=虽漏一些内容但包含多数内容要点，语言基本满足任务需求，错误不影响理解。
                            【判分铁律】必须先确定唯一档位，再在档内给定分数；严禁跨档取半档（如7.5/13.5/9.5分），严禁逐句或按要点加分拼凑定档。字数严重不足或跑题可降档并在评语说明。
                            只输出严格 JSON（不要代码围栏）：{"band":"第X档","score":数字,"maxScore":满分,"isOk":是否进入满分档,"lostPoints":["具体失分原因"],"comment":"总分与档位说明（第一行写：得分 X / 满分｜官方第X档），随后逐段点评亮点与问题，并给出该档次提分改写建议"}。score 必须是 JSON 数字（不可写成字符串、不可缺失、不可 NaN），且必须在 0 到 maxScore 之间。个人风格偏好只能调整措辞语气，不得改变档次区间与判分铁律。
                            """.trim()),
            protoDef("frag_proto_drill", "复现判题输出协议（客观识别/按空）", 10, 3,
                    "客观题 AI 只识别图中作答、程序判分：选择给字母，填空给 blanks 数组，及 verdict/score/maxScore/recognizedAnswer JSON 契约。",
                    "AI 只识别作答 + blanks/recognizedAnswer 保留大小写 + verdict/score/maxScore JSON",
                    """
                            【判分口径与输出协议·必须严格遵守】
                            1. 你在此环节只负责「识别图片中的作答内容」，不负责决定最终分数：选择题由程序按选项字母判对错，填空题由程序按空判等（对=该空满分/错=0，不给过程分）。任何单点得分不得超过该点满分，总分 score 不得超过 maxScore。
                            2. 只输出严格 JSON（不要代码围栏，不要多余解释）：{"verdict":"OK或WRONG","score":数字,"maxScore":数字,"recognizedAnswer":"识别摘要字符串","blanks":["第1空作答","第2空作答"],"comment":"简洁评语"}。
                            3. 选择题 recognizedAnswer 铁律：只写从图片里真实看清的选项字母（大写 A-J，多个直接连写如 AC），禁止猜测；实在看不清就写空字符串 ""。选择题 blanks 可省略或输出 []。
                            4. 填空题 blanks 铁律：优先在 blanks 数组按题目空格顺序逐空填写识别出的纯作答内容（每空一个字符串，如 "7/12" 或 "\\frac{7}{12}" 或 "x"；必须保留原始大小写和 LaTeX 反斜杠，禁止把 x 写成 X、禁止把 \\frac 写成 \\FRAC）。卷面该空明显空白未作答时对应元素写 ""；整道题字迹模糊完全无法辨认时输出空数组 [] 且 recognizedAnswer 写 ""。recognizedAnswer 同步填识别内容摘要（多空用中文分号连接，看不清写 ""）。
                            5. score 必须是 0 到 maxScore 之间的 JSON 数字（不可写成字符串、不可缺失、不可 NaN），verdict 只能取 OK 或 WRONG（程序判分时会以程序结果覆盖你的 score/verdict，但这两个字段仍须合法存在）。
                            """.trim()),
            protoDef("frag_proto_tutor_facts", "精讲事实锚定输出协议", 10, 4,
                    "锁定 facts 步骤 JSON 字段 facts/figureFacts/asked/answerFormat/traps/figureClear/conflicts。",
                    "facts/figureFacts/asked/answerFormat/traps/figureClear/conflicts JSON（本步不提供官方答案）",
                    """
            【输出协议·严格 JSON】
            此时不提供官方答案，禁止猜测答案。只根据题干与题图输出严格 JSON（不要 Markdown 代码围栏，不要多余解释）：
            {"facts":["条件1：精确写出已知数值、符号、区间、单位或题干限定（逐条列出）"],"figureFacts":["题图观察：写出图上能看清的坐标刻度、标注数字、区域面积数字、曲线走向与交点位置；若未附清晰图或某项看不清必须明确写未辨认清楚"],"asked":"本题要求解的目标量","answerFormat":"最终答案应写成什么形式（如选择题选项字母 / 填空题带单位与精度 / 解答题结论形式）","traps":["本题题干中最容易误读的一处细节"],"figureClear":true或false,"conflicts":["题干条件、题图读数之间有矛盾时逐条写出；没有就给空数组"]}
            铁律：若附带了题图，图中数值只能写你真正从图上读到的；看不清宁可写“未辨认清楚”，严禁猜测编造数字。
            """.trim()),
            protoDef("frag_proto_tutor_plan", "精讲结构规划输出协议", 10, 5,
                    """
            锁定 plan 步骤独立推导与块规划 JSON 字段 derivedAnswer/officialMatch/verifyNote/blocks(title/goal/needsDiagram/diagramReason/diagramSpec)。
            """.trim(),
                    "derivedAnswer/officialMatch/verifyNote/blocks[{title,goal,needsDiagram,diagramReason,diagramSpec}] JSON",
                    """
            【输出协议·严格 JSON】
            只输出 JSON（不要代码围栏），字段结构固定如下：
            {"derivedAnswer":"你独立推导出的最终答案（简洁）","officialMatch":true或false,"verifyNote":"与官方答案核对说明（如不一致必须写清原因，以独立推导与事实锚点为准）","blocks":[{"title":"精炼贴题的中文小标题（6~14字，体现本题具体内容，不要泛泛叫模块一）","goal":"本块具体讲透什么（一句话概括：面向首刷卡壳的同学，用大白话点出具体卡点）","needsDiagram":true或false,"diagramReason":"一句话说明本块为何必须配图或为何不需要配图","diagramSpec":"仅当 needsDiagram=true 时必填：图上必须画出哪些对象、区域、刻度、正负号与关键标注（数值只能取自事实锚点）；false 时填空字符串"}]}
            铁律：顶层键名必须是 derivedAnswer、officialMatch、verifyNote、blocks（不要使用 sequence 或 mainLine）；blocks 为 3~5 个块，每块键名固定为 title、goal、needsDiagram、diagramReason、diagramSpec。
            """.trim()),
            protoDef("frag_proto_tutor_write", "精讲讲义正文格式协议", 10, 6,
                    "锁定讲义正文 Markdown 输出边界、公式定界符与配图代码块（diagram 结构化图优先、SVG 兜底）输出条件。",
                    "纯 Markdown 正文（无 # 标题/无外层围栏）+ $...$ / $$...$$ + 配图代码块条件与规范",
                    """
            【讲义正文输出协议·必须严格遵守】
            1. 只输出本块正文 Markdown：不要任何 # 开头的标题行（含 #、##、###），不要用 ```markdown 或 ``` 围栏包住整篇正文，不要输出 JSON。
            2. 公式定界符：行内 $...$（$ 内侧不留空格、不跨行），独立公式 $$...$$ 独占段落且前后空行。
            3. 配图（默认形态是 ```diagram 结构化图，SVG 是兜底）：
               · needDiagram=true 时必须在正文合适位置输出配图，默认且优先用 ```diagram；
               · 只有本块内容确实无法用「步骤节点/结构节点 + 文字」表达时——精确几何图形与阴影面积、函数曲线与坐标刻度、受力分解、电路拓扑、需要辅助线的作图——才允许改用 ```svg，并在图前单独一行写「（几何图形，需矢量绘制）」；
               · 同一块不要同时输出 diagram 与 svg；needDiagram=false 时非必要不配图。
            默认使用下面的结构化配图协议；仅在结构化图确实表达不了时，按协议末尾的 SVG 兜底规范输出：
            {{frag:frag_diagram_spec}}
            """.trim()),
            protoDef("frag_proto_tutor_review", "精讲终审输出协议", 10, 7,
                    "锁定 review 步骤审查 JSON 字段 pass/issues(blockKey/instruction)。",
                    "{\"pass\":true,\"issues\":[{\"blockKey\":\"b1\",\"instruction\":\"...\"}]} JSON",
                    """
            【输出协议·严格 JSON】
            只输出 JSON（不要代码围栏），最多列 5 个最重要的硬伤，无硬伤返回空 issues 数组：
            {"pass":true或false,"issues":[{"blockKey":"对应输入中的块标识（如 b1）","instruction":"明确指出哪一处数字/公式/图/格式错了以及应改成的正确内容"}]}
            铁律：顶层键名只能是 pass 与 issues；issue 项键名只能是 blockKey 与 instruction；不要输出 blocks 数组。
            """.trim()),
            protoDef("frag_proto_tutor_fix", "精讲修订输出协议", 10, 8,
                    "锁定 fix 步骤修订后纯 Markdown 正文输出与原图保留/重画规则。",
                    "修订后纯 Markdown 正文（无 # 标题/无外层围栏）+ 原图自动保留或新图替换规则",
                    """
            【修订输出协议·必须严格遵守】
            1. 只输出修订后的本块完整 Markdown 正文：不要任何 # 标题行，不要代码围栏包外层，不要输出 JSON。
            2. 公式格式：行内 $...$（内侧不留空格、不跨行），独立公式 $$...$$ 前后空行。
            3. 配图处理：如果本次修改不涉及图、且你不输出任何新的配图代码块，程序会自动保留原有全部配图；如果需要重画错图或补图（或必要配图块缺图），请在正文合适位置直接输出新的配图代码块，默认用 ```diagram 结构化图，表达不了的几何/曲线/受力/电路才用 ```svg：
            {{frag:frag_diagram_spec}}
            """.trim()),
            protoDef("frag_proto_tutor_fixdia", "精讲补图输出协议", 10, 9,
                    "锁定 fixdia 步骤仅输出单张配图的格式（diagram 结构化图优先、SVG 兜底）与绘图规范。",
                    "仅 1 个配图代码块（```diagram 优先 / ```svg 兜底，可附 <=30 字引导句）",
                    """
            【补图输出协议·必须严格遵守】
            请只输出一张配图：默认且优先输出一个 ```diagram 结构化图代码块；只有精确几何图形、函数曲线、受力分解、电路拓扑这类「文字节点表达不了」的内容，才改用一个 ```svg 代码块并写明「（几何图形，需矢量绘制）」。可在图前写一句不超过 30 字的看图引导语，不要任何 # 标题，不要复述整段正文，不要代码围栏包外层，不要输出 JSON。图上数值与刻度严格取自事实锚点，严禁编造。协议如下：
            {{frag:frag_diagram_spec}}
            """.trim()),
            protoDef("frag_proto_daily_generate", "每日一句生成输出协议", 10, 10,
                    "锁定每日一句 AI 生成 JSON 数组元素字段 text/character/source/note 与真实性底线。",
                    "JSON 数组 text/character/source/note（字段名 character 不是 characterName）+ 真实性四字段",
                    """
            【输出协议·严格 JSON 数组】
            只输出 JSON 数组（不要解释、不要 Markdown 代码块），每个元素恰好四个字段：
            [{"text":"台词原句（逐字准确，不带引号，不改写不缩写）","character":"角色名或作者名（必须与台词真实归属一致）","source":"作品官方名（影视剧/动漫/游戏/书籍/篇名；皮肤或语音名不写，记不准留空）","note":"可选背景点题（15-35字），没有就空字符串"}]
            硬性约束：
            1. 字段名必须是 text、character、source、note（角色字段用 character，不是 characterName）。
            2. 条数不得超过用户要求的条数；不足时按实际准确条数输出，绝不用其他角色/作品的句子或仿写句子凑数。
            3. 每条都必须同时满足「真实存在、逐字准确、角色与出处无误、符合本次补充主题与要求」；拿不准或不符合主题的条目直接不输出。
            4. 若用户消息提供了「参考台词清单」（不是「无」），text 必须逐字摘自该清单，不得使用清单之外的自造句。
            """.trim()),
            protoDef("frag_proto_daily_check", "每日一句核对输出协议", 10, 11,
                    "锁定台词真实性核对标准与 JSON 数组 id/verdict/reason 字段（verdict 取 ok 或 suspect）。",
                    "核对标准 + id/verdict(ok|suspect)/reason JSON 数组",
                    """
            【核对标准与输出协议·必须严格遵守】
            1. 判 ok 的标准：确有其句（或原台词的通行忠实引用，仅个别虚词微差可判 ok 但在 reason 注明），且角色与出处对应正确。张冠李戴、角色错配、出处错配、查无此句或拿不准的一律判 suspect 并在 reason 说明疑点或正确归属。
            2. 不要因为句子通顺、像那个角色说话就判 ok。
            3. 只输出 JSON 数组，与输入一一对应：[{"id":"原输入id数字","verdict":"ok 或 suspect","reason":"30字内核对依据或疑点说明"}]。
            """.trim()),
            protoDef("frag_proto_daily_parse", "每日一句拆条输出协议", 10, 12,
                    "锁定文本拆条 JSON 数组字段 text/characterName/source/note（注意字段名为 characterName）。",
                    "JSON 数组 text/characterName/source/note",
                    """
                            【输出协议·严格 JSON 数组】
                            只输出 JSON 数组（不要解释、不要 Markdown 代码块），每个元素格式：
                            [{"text":"原句原文","characterName":"角色名或作者名","source":"出处作品名","note":"15-35字点题短评"}]
                            注意字段名必须是 characterName（不是 character）；若某句在原文未标明角色/出处可留空字符串，不要瞎编；最多抽取 30 条。
                            """.trim()),

            // ==================== 判卷 ====================
            new Def("grade_subjective", "RUNTIME", "主观题判卷（通用）", "grading", "判卷与批改", "success", 20, 21,
                    "用于非英语主观题的文字或图片作答批改：依据参考答案逐问诊断并输出结构化判分 JSON。",
                    List.of("题库 / 研习 / 题库管理 · 主观题 AI 判卷"),
                    "template", "判卷服务分别将 System 正文与 User 模板渲染后的全文发送给模型；若考生上传作答图片则走视觉通道一并发送图片。",
                    "由后端在调用前自动注入满分、题干、参考答案、评分要点、考生作答与图像说明等变量，无需手工拼 JSON。",
                    GRADE_SYS, GRADE_USER, GRADE_VARS),

            new Def("grade_english", "RUNTIME", "英语作文官方档次判卷", "grading", "判卷与批改", "success", 20, 22,
                    "考研英语小作文（满分10分）与大作文（满分20分）专用：严格按官方档次定档判分，禁跨档半分、禁逐句加总。",
                    List.of("英语空间 · 翻译/小作文/大作文 AI 判卷"),
                    "template", "渲染 System 与 User 全文后发送模型；若上传手写图片则连同图片走视觉通道。判分结果解析 JSON 中 band 与 score。",
                    "考研英语考试仍按英语官方档次标准评分，此槽位用于判分风格微调；英语官方档次区间与判分铁律由绑定协议片段强制保证。",
                    ENG_GRADE_SYS, "题目满分：{{maxScore}} 分\n\n【作文题目要求】\n{{stem}}\n\n【参考范文】\n{{answer}}\n\n【评分参考/解析】\n{{analysis}}\n\n【考生作文】\n{{answerText}}{{imageNote}}\n\n{{frag:frag_proto_grade_english}}", GRADE_VARS),

            new Def("drill_vision", "RUNTIME", "复现图片作答判题", "grading", "判卷与批改", "success", 20, 23,
                    "错题复现页对手写作答图片（含纯文本）进行 AI 读图判题，输出 OK/WRONG 判定与简洁评语。",
                    List.of("错题复现 · 图片/文本作答 AI 判题"),
                    "template", "将渲染后的 System 与 User 连同考生作答图片一起传给视觉模型接口（callVision），解析返回 JSON 的 verdict/score/maxScore/comment。",
                    "后端自动注入题型、满分、题干、官方答案与文本作答变量；如需传图片在沙盒「图片 URL」栏填入。",
                    DRILL_SYS, DRILL_USER, vars(
                            variable("qType", "题型（如 choice/fill/subjective）", true, "choice"),
                            V_MAX, V_SUBJECT_CTX, V_STEM, V_ANSWER,
                            variable("answerText", "考生同时输入的文本作答", true, "C"))),

            // ==================== AI 对话 ====================
            new Def("chat", "RUNTIME", "AI 助手对话 System 底座", "chat", "AI 对话", "primary", 30, 31,
                    "AI 对话页全局系统底座提示词，由系统按拼接模式在其后追加空间环境、上下文与多轮历史。",
                    List.of("AI 助手对话页 · 流式对话请求"),
                    "concat", "ChatController 将本槽位 System 与空间环境/对话历史拼入 System 消息；User 消息使用本槽位渲染后的 User 模板文本（并自动追加个人偏好）。",
                    "User 消息由后端直接作为回复指令传给模型，个人偏好会自动追加在末尾。",
                    CHAT_SYS, "请直接回复用户最新的一条消息（用 Markdown）。", vars(V_LEARNER_CTX)),

            // ==================== 每日一句 ====================
            new Def("daily_generate", "RUNTIME", "每日一句 · AI 补句", "daily", "每日一句", "warning", 40, 41,
                    "每日一句抽句库不足时 AI 生成真实可查的原句、角色与出处（输出 JSON 数组）；优先服从本次补充主题与要求，主题指定角色/作品时全部条目只出该对象。",
                    List.of("每日一句 · 抽句自动补库 / 句库抽屉 AI 生成候选预览"),
                    "template", "服务渲染 System 与 User 全文后调用模型文本接口，解析 JSON 数组（字段 text/character/source/note）。",
                    "系统注入 categoryLabel、categoryDescr、count、theme、referenceLines（角色主题自动联网检索的角色语音清单）、roleDistribution、recentRoles、recentQueue 及 learnerContext。",
                    DAILY_GEN_SYS, DAILY_GEN_USER, vars(
                            variable("categoryLabel", "目标分类名称", true, "王者荣耀"),
                            variable("categoryDescr", "分类说明", false, "英雄原台词"),
                            variable("count", "本次需要条数（1–3）", true, "2"),
                            variable("theme", "本次补充主题与要求（角色/作品/情绪主题，最高优先级；无则填「无」）", false, "玛薇卡"),
                            variable("referenceLines", "角色语音参考清单（系统按主题联网检索；无则「无」）", true, "无"),
                            variable("roleDistribution", "已有角色与条数分布", true, "李白(4)、诸葛亮(2)"),
                            variable("recentRoles", "最近刚写过的角色", true, "李白"),
                            variable("recentQueue", "最近已出队列原句清单", true, "1. 长风破浪会有时"),
                            variable("learnerContext", "学习者背景（系统按备考档案自动注入）", false, "备考硕士研究生考试"))),

            new Def("daily_comment", "RUNTIME", "每日一句 · 每日短评", "daily", "每日一句", "warning", 40, 42,
                    "根据抽中的原句结合学习者背景写一句 22~45 字短评；纯文本输出，个人语气偏好自由度最高。",
                    List.of("每日一句 · 今日卡片短评生成"),
                    "template", "分别渲染 System 与 User 全文后调用模型文本接口，返回正文去首尾空白后作为短评缓存展示。",
                    "系统注入 text、characterName、source 与 learnerContext；个人偏好追加适合定制语气。",
                    DAILY_COMMENT_SYS, "台词原文：{{text}}\n角色/作者：{{characterName}}\n出处：{{source}}\n\n请写今天的短评。", vars(
                            variable("text", "台词原文", true, "路虽远，行则将至；事虽难，做则必成。"),
                            variable("characterName", "角色/作者名", true, "荀子"),
                            variable("source", "出处作品", true, "《荀子·修身》"),
                            variable("learnerContext", "学习者背景（系统按备考档案自动注入）", false, "备考硕士研究生考试"))),

            new Def("daily_check", "RUNTIME", "每日一句 · 台词核对", "daily", "每日一句", "warning", 40, 43,
                    "批量核对台词真实性、角色与出处匹配度，判 ok / suspect 并给出核对依据。",
                    List.of("每日一句 · 后台核对 / 公共句 AI 核对参考"),
                    "template", "渲染后调用模型文本接口，解析 JSON 数组 id/verdict/reason（verdict=ok 判通过，其余判存疑）。",
                    "系统自动把待核对条目序列化为 JSON 数组注入 itemsJson。",
                    DAILY_CHECK_SYS, "待核对清单（JSON）：\n{{itemsJson}}\n\n{{frag:frag_proto_daily_check}}", vars(
                            variable("itemsJson", "待核对台词列表 JSON 数组字符串", true, "[{\"id\":1,\"text\":\"你灵活一点\",\"character\":\"某某\",\"source\":\"某剧\"}]"))),

            new Def("daily_parse", "RUNTIME", "每日一句 · 原文拆条", "daily", "每日一句", "warning", 40, 44,
                    "把用户粘贴的一段原文（剧本、书摘、台词合集）拆解为标准每日一句候选 JSON 数组。",
                    List.of("每日一句 · 我的专属句库 · 粘贴原文拆条"),
                    "template", "分别渲染 System 与 User 全文后调用模型文本接口，解析返回的 JSON 数组（字段 text/characterName/source/note）。",
                    "系统自动将粘贴原文注入 rawText。",
                    DAILY_PARSE_SYS, "待拆条原文：\n{{rawText}}\n\n{{frag:frag_proto_daily_parse}}", vars(
                            variable("rawText", "用户粘贴的原始长文本", true, "苟有恒何必三更眠五更起，最无益莫过一日曝十日寒。——胡居仁"))),

            // ==================== AI 精讲 ====================
            new Def("tutor_facts", "RUNTIME", "精讲第1步 · 事实锚定", "tutor", "AI 精讲", "warning", 50, 51,
                    "客观读题与事实锚定：逐条提取题干条件、题图数值、求解目标、作答形式与易误读细节，不提前推导解法。",
                    List.of("AI 精讲流水线 · facts 步骤"),
                    "template", "服务解析 facts/figureFacts/asked/answerFormat/traps/figureClear/conflicts JSON 作为后续步骤事实锚点。",
                    "系统注入 questionContext（题干与题图上下文，此步不含官方答案）与题干原文 stem。",
                    TUTOR_FACTS_SYS, "{{questionContext}}\n\n所属学科范围：{{subjectContext}}\n\n{{frag:frag_proto_tutor_facts}}", vars(
                            variable("questionContext", "题干与题图上下文文本（不含官方答案）", true, "【题干】求泊松分布的二阶原点矩……"),
                            variable("stem", "题干 Markdown 原文", false, "求泊松分布的 E(X^2)。"),
                            variable("subjectContext", "所属学科范围（系统按题目科目代码自动注入）", false, "数学一 / 计算机学科专业基础"))),

            new Def("tutor_plan", "RUNTIME", "精讲第2步 · 结构规划与独立推导", "tutor", "AI 精讲", "warning", 50, 52,
                    "独立推导并与官方答案核对，量身定制 3~5 个精讲块及按需配图决策。",
                    List.of("AI 精讲流水线 · plan 步骤"),
                    "template", "服务读取 derivedAnswer/officialMatch/verifyNote/blocks 生成后续逐块撰写步骤。",
                    "系统注入 questionContext、factsJson、personalCtx（首刷档案，公共精讲自动降级为通用说明）、feedback、imageUrlsJson 等。",
                    TUTOR_PLAN_SYS, TUTOR_PLAN_USER, vars(
                            variable("questionContext", "题干与官方答案上下文文本", true, """
            【题干】……
            【官方答案】……
            """.trim()),
                            variable("factsJson", "审题事实锚点 JSON", true, "{\"facts\":[\"λ=2\"]}"),
                            variable("personalCtx", "学习者首刷档案文本", true, "（全站公共精讲：通用说明）"),
                            variable("feedback", "用户重编特别要求（无则「无」）", false, "无"),
                            variable("imageUrlsJson", "可用原图 URL 列表 JSON", false, "[]"),
                            variable("stem", "题干原文", false, "求二阶矩"),
                            variable("officialAnswer", "官方答案 Markdown", false, "答案：6"),
                            variable("subjectContext", "所属学科范围（系统按题目科目代码自动注入）", false, "数学一 / 计算机学科专业基础"))),

            new Def("tutor_write", "RUNTIME", "精讲第3步 · 讲义正文写作", "tutor", "AI 精讲", "warning", 50, 53,
                    "按规划逐块撰写讲义正文：先人话后公式、不跳步、按题型专项作答要求写透，按需输出 SVG 原理图。",
                    List.of("AI 精讲流水线 · write 步骤（逐块调用）"),
                    "template", "服务从 Markdown 正文抽取 ```svg 块回填占位符并保存本块正文与原理图列表。",
                    """
            系统注入 questionContext、factsJson、derivedAnswer、imageUrlsJson、prevSummary、personalCtx、feedback、title、goal、qTypeLabel、needDiagram、diagramReason、diagramSpec。
            """.trim(),
                    TUTOR_WRITE_SYS, TUTOR_WRITE_USER, vars(
                            variable("questionContext", "题干与官方答案上下文文本", true, "【题干】……"),
                            variable("factsJson", "事实锚点 JSON", true, "{\"facts\":[]}"),
                            variable("derivedAnswer", "全篇独立推导最终结论", true, "6"),
                            variable("imageUrlsJson", "允许引用的原图 URL JSON", false, "[]"),
                            variable("prevSummary", "前面讲义块内容摘要", false, "- 前序块：讲了期望"),
                            variable("personalCtx", "学习者首刷错因参考文本", false, "混淆期望与二阶矩"),
                            variable("feedback", "用户特别反馈要求（无则「无」）", false, "无"),
                            variable("title", "本块标题", true, "方差公式的拆解"),
                            variable("goal", "本块目标", true, "讲清为什么要减均值平方"),
                            variable("qTypeLabel", "题型中文名（选择题/填空题/解答题）", true, "解答题"),
                            variable("needDiagram", "是否必要配图块（true/false）", true, "false"),
                            variable("diagramReason", "配图必要性判定原因", false, "公式推导即可讲清"),
                            variable("diagramSpec", "图上必须表达的内容", false, ""),
                            variable("subjectContext", "所属学科范围（系统按题目科目代码自动注入）", false, "数学一 / 计算机学科专业基础"))),

            new Def("tutor_review", "RUNTIME", "精讲第4步 · 终审校对", "tutor", "AI 精讲", "warning", 50, 54,
                    "对全篇讲义草稿做硬伤终审（数值、公式、逻辑矛盾、缺必需图与客观格式问题），忽略措辞审美偏好。",
                    List.of("AI 精讲流水线 · review 步骤"),
                    "template", "服务读取 pass 与 issues[{blockKey,instruction}] 决定需要进入终审修订步骤的块。",
                    "系统注入 stem、officialAnswer、derivedJson、factsJson、feedback、blocksBrief（各块正文与图文字标注汇总）。",
                    TUTOR_REVIEW_SYS, TUTOR_REVIEW_USER, vars(
                            variable("stem", "题干与上下文", true, "求二阶原点矩"),
                            variable("officialAnswer", "官方答案", true, "6"),
                            variable("derivedJson", "独立推导结论 JSON", true, "{\"derivedAnswer\":\"6\"}"),
                            variable("factsJson", "事实锚点 JSON", true, "{}"),
                            variable("feedback", "用户重编特别要求（无则「无」）", false, "无"),
                            variable("blocksBrief", "各讲义块正文与原理图文字标注汇总（含 blockKey 分隔行）", true, """
            --- blockKey=b1 标题：…… ---
            正文……
            """.trim()),
                            variable("subjectContext", "所属学科范围（系统按题目科目代码自动注入）", false, "数学一 / 计算机学科专业基础"))),

            new Def("tutor_fix", "RUNTIME", "精讲修订 · 单块纠错改写", "tutor", "AI 精讲", "warning", 50, 55,
                    "针对审查或用户反馈指出的硬伤对单个讲义块做最小必要修订，未改图时自动保留原有原理图。",
                    List.of("AI 精讲流水线 · fix 步骤"),
                    "template", "服务从修订后正文抽取 ```svg 块；若未输出新图且原块有图则自动沿用原图。",
                    """
            系统注入 stem、officialAnswer、derivedJson、factsJson、feedback、imageUrlsJson、title、needDiagram、instruction、oldDiagramCount、oldBody。
            """.trim(),
                    TUTOR_FIX_SYS, TUTOR_FIX_USER, vars(
                            variable("stem", "题干", true, "求二阶原点矩"),
                            variable("officialAnswer", "官方答案", true, "6"),
                            variable("derivedJson", "独立推导结论 JSON", true, "{\"derivedAnswer\":\"6\"}"),
                            variable("factsJson", "事实锚点 JSON", true, "{}"),
                            variable("feedback", "用户之前特别要求（无则「无」）", false, "无"),
                            variable("imageUrlsJson", "允许引用原图 URL JSON", false, "[]"),
                            variable("title", "本块标题", true, "方差公式拆解"),
                            variable("needDiagram", "是否必要配图块（true/false）", true, "false"),
                            variable("instruction", "审核修改意见", true, "第 2 步把 E(X)^2 误写成了 E(X^2)，请改正"),
                            variable("oldDiagramCount", "本块原有原理图数量", true, "1"),
                            variable("oldBody", "本块原正文", true, "原讲义正文……"),
                            variable("subjectContext", "所属学科范围（系统按题目科目代码自动注入）", false, "数学一 / 计算机学科专业基础"))),

            new Def("tutor_fixdia", "RUNTIME", "精讲补图 · 原理图重绘", "tutor", "AI 精讲", "warning", 50, 56,
                    "当必要配图块缺少原理图时单独调用模型绘制符合规范的 SVG 图并插入正文。",
                    List.of("AI 精讲流水线 · fixdia 补图步骤"),
                    "template", "服务从返回内容中抽取 ```svg 代码块写入对应讲义块原理图列表。",
                    "系统注入 questionContext、factsJson、title、goal、diagramReason、diagramSpec、body、feedback。",
                    TUTOR_FIXDIA_SYS, TUTOR_FIXDIA_USER, vars(
                            variable("questionContext", "题干与官方答案上下文文本", true, "【题干】……"),
                            variable("factsJson", "事实锚点 JSON", true, "{}"),
                            variable("title", "本块标题", true, "几何关系"),
                            variable("goal", "本块目标", true, "讲清阴影面积正负"),
                            variable("diagramReason", "必须配图原因", true, "几何面积关系文字易讲岔"),
                            variable("diagramSpec", "图上必须表达的内容", true, "阴影区域与正负号标注"),
                            variable("body", "本块现有正文", true, "本块讲解正文……"),
                            variable("feedback", "用户本次特别要求（无则「无」；图的内容要素优先按它）", false, "无"),
                            variable("stem", "题干原文", false, "求面积"),
                            variable("subjectContext", "所属学科范围（系统按题目科目代码自动注入）", false, "数学一 / 计算机学科专业基础"))),

            new Def("provider_ping", "RUNTIME", "模型连接测试探测词", "system", "系统连接测试", "default", 60, 61,
                    "AI 工坊「测试连接」时发送给目标模型的固定探针 System 提示词，要求仅回复「连接正常」。",
                    List.of("AI 工坊 · 提供商测试连接 / 连通性探测"),
                    "template", "测试连接时将该正文作为 System 消息，User 固定为「ping」发送给目标模型。",
                    "无业务变量；不开放个人定制，避免破坏连接测试预期回包。",
                    "你是模型接口连通性测试助手，仅回复“连接正常”。", "ping", List.of())
    );

    private static Def protoDef(String key, String title, int groupSort, int sortOrder, String summary, String contractDesc, String content) {
        return new Def(key, "FRAGMENT", title, "protocol", "系统协议片段", "info", groupSort, sortOrder,
                summary + "（绑定保护：无论个人模板如何修改，运行时会强制确保协议生效）",
                List.of("绑定槽位的运行时协议兜底", "对应 RUNTIME 模板可通过 {{frag:" + key + "}} 原位引用"),
                "protocol", "协议片段通过槽位的 protocol_fragment_key 绑定：渲染时若模板未显式引用或遗漏了协议内容，系统会自动将其拼接到最终 User 消息末尾并一并留档。",
                "协议内容不可被个人副本覆盖；个人偏好与私有正文均不得删除 " + contractDesc + " 的约束效力。",
                content, "", List.of());
    }

    /** 默认允许普通用户个人定制的 14 个 RUNTIME 槽位（provider_ping 不开放）。 */
    public static final Set<String> PERSONAL_DEFAULT_SLOTS = Set.of(
            "grade_subjective", "grade_english", "drill_vision", "chat",
            "daily_generate", "daily_comment", "daily_check", "daily_parse",
            "tutor_facts", "tutor_plan", "tutor_write", "tutor_review", "tutor_fix", "tutor_fixdia"
    );

    /** RUNTIME 槽位默认绑定的输出协议片段 key。 */
    public static final Map<String, String> PROTOCOL_BY_SLOT = new LinkedHashMap<>();

    static {
        PROTOCOL_BY_SLOT.put("grade_subjective", "frag_proto_grade_subjective");
        PROTOCOL_BY_SLOT.put("grade_english", "frag_proto_grade_english");
        PROTOCOL_BY_SLOT.put("drill_vision", "frag_proto_drill");
        PROTOCOL_BY_SLOT.put("tutor_facts", "frag_proto_tutor_facts");
        PROTOCOL_BY_SLOT.put("tutor_plan", "frag_proto_tutor_plan");
        PROTOCOL_BY_SLOT.put("tutor_write", "frag_proto_tutor_write");
        PROTOCOL_BY_SLOT.put("tutor_review", "frag_proto_tutor_review");
        PROTOCOL_BY_SLOT.put("tutor_fix", "frag_proto_tutor_fix");
        PROTOCOL_BY_SLOT.put("tutor_fixdia", "frag_proto_tutor_fixdia");
        PROTOCOL_BY_SLOT.put("daily_generate", "frag_proto_daily_generate");
        PROTOCOL_BY_SLOT.put("daily_check", "frag_proto_daily_check");
        PROTOCOL_BY_SLOT.put("daily_parse", "frag_proto_daily_parse");
    }

    /** 系统统一注入的上下文变量名（不要求用户在沙盒手动提供，缺失时自动补齐）。 */
    public static final Set<String> AUTO_CONTEXT_VARS = Set.of("learnerContext", "subjectContext");

    /** 全部内置默认按 key 索引（供缺失自补种与常量查询使用）。 */
    public static final Map<String, Def> BY_KEY = new LinkedHashMap<>();

    static {
        for (Def d : ALL) BY_KEY.put(d.key(), d);
    }

    public static List<String> allSlotKeys() {
        List<String> keys = new ArrayList<>();
        for (Def d : ALL) keys.add(d.key());
        return keys;
    }
}
