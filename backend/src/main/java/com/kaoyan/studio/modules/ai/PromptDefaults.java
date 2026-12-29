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

    private static final String VERBATIM_DESC = "每次渲染后原样替换 System 正文中的 {{变量}} 与 {{frag:片段}}，替换后的全文作为本次模型调用的 System 消息原样发送。";
    private static final String TUTOR_DESC = "精讲流水线对应步骤先渲染 System 正文与 User 模板得到双提示词全文，随即调用视觉/文本模型接口发送（同时携带该题题图图片）；发送全文同步写入精讲步骤留档供展示。";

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

    private static final String CHAT_USER = "用户消息与对话上下文由系统在 User 消息中按既定结构拼装：\n- 空间环境/当前视图信息（如有）\n- 最近对话历史\n- 用户最新提问\n\n（本槽位由系统按拼接模式组装 User 消息，下方附加个人偏好。）\n{{userPrompt}}";

    // ==================== 每日一句 ====================

    private static final String DAILY_GEN_SYS = """
            你在为一位学习者的「每日一句」台词/金句库补充条目。学习者背景：{{learnerContext}}
            选题要求：
            1. 原句必须真实存在、出处与角色真实可查，严禁编造名言、伪托名言或拼凑句子。
            2. 优先选择能贴合学习者日常备考/学习处境的句子（关于专注、积累、坚持、挫折、平常心、长期主义），但句意本身须隽永有味道，不生硬喊口号。
            3. 角色名与出处摊开写清（如「王阳明·《传习录》」「宫崎骏·《千与千寻》」风格统一，角色与作品对应准确，诗词写作者与篇名）。
            4. 单次只生成要求的数量（默认 1-3 条），宁缺毋滥；若用户指定方向则优先满足指定方向，没指定方向则自行决定。
            5. 避开【近期已出现句】，也避开【近期避坑句】中语义高度重复或同一句换角色重出的条目。
            只输出严格 JSON 数组，不要解释、不要 Markdown 代码块。
            """.trim();

    private static final String DAILY_GEN_USER = "补充方向：{{direction}}\n补充数量：{{count}} 条\n\n【近期已出现句】（勿重复）\n{{recentQueue}}\n\n【近期避坑句】\n{{recentBan}}\n\n{{frag:frag_proto_daily_generate}}";

    private static final String DAILY_COMMENT_SYS = """
            你是陪学习者走到目标考试前的过来人。当前学习者背景：{{learnerContext}}。
            给你一句原句台词和它的角色、出处，请写一句 22 到 45 字的短评：贴着台词本身的意思，落到他当下的学习与备考处境上（刷题、错题、背单词、积累或心态日常都行），语气要真，不喊口号，不用感叹号堆情绪。
            只输出短评正文：不要引号，不要复述台词，不要另外编造任何名言、台词或出处。
            """.trim();

    private static final String DAILY_CHECK_SYS = "你是台词校对员。逐条判断台词是否真实存在、角色与出处是否对得上，不要因为它听起来像那个人说的话就判通过。只输出严格 JSON 数组。";

    private static final String DAILY_PARSE_SYS = "你是原文拆条助手。从用户粘贴的文本中抽取适合每日一句的原句条目。只输出严格 JSON 数组，不要解释、不要 Markdown 代码块。";

    // ==================== AI 精讲 ====================

    private static final String TUTOR_FACTS_SYS = "你是严谨细致的审题专家，能为不同学科的试题客观读题与事实锚定，不提前推导解法。";

    private static final String TUTOR_PLAN_SYS = """
            你是资深主讲老师。请根据题目学科特点先完全独立推导得到你自己的答案（不得用官方答案倒推），再与官方答案核对。讲解结构必须因题制宜，绝不套用固定模板名。
            """.trim();

    private static final String TUTOR_PLAN_USER = """
            【题干与题图信息】
            {{questionContext}}

            【事实锚点 JSON】
            {{factsJson}}

            【官方参考答案】
            {{officialAnswer}}

            【独立推导结果】
            {{derivedJson}}

            【补充要求】
            {{extraInstruction}}

            【结构要求】
            按顺序输出讲解块序列（sequence）。块类型仅限以下五种，按题目真实需要取舍与排序，不要凑数：
            - step：一个核心解题步骤或知识点的完整讲解（标题概括这一步做什么）。
            - insight：关键突破/本质洞察（“为什么想到这一步”“这个方法什么时候灵”）。
            - pitfall：易错点/命题陷阱提醒（具体指出哪种错误思路为什么会错）。
            - compare：易混概念、方法或公式对比辨析（列表格式见写作规范）。
            - diagram：必须借助配图才能讲清的原理图/结构图/流程图/几何图（仅当纯文字无法让初学者建立直观时插入，不要为凑图而配图；编号 d1、d2… 连续不重复，且每张图都必须在 visualizations 里给出对应的绘制目标、必画元素与配图理由）。

            【配图必要场景参考】（结合本题学科判断，非本学科不硬套）
            - 理工/计算机：链表指针变动、树/图遍历过程、操作系统进程状态转换、内存分页地址转换、电路/力学受力分析、几何图形与空间关系等。
            - 数学/统计：函数图像与单调凹凸性、积分区域与旋转体体积、概率分布几何意义、向量几何关系等。
            - 文史/经管/法学：论证结构链条、概念关系图、制度演变时间轴、因果传导机制等。纯概念文字能讲清的不要硬配示意图。
            """.trim() + "\n\n{{frag:frag_proto_tutor_plan}}";

    private static final String TUTOR_WRITE_SYS = """
            你是金牌主讲老师。当前讲解学科领域：{{subjectContext}}。讲课像面对面带学生做题：先讲人话直觉，再给严格推导，通俗易懂但不失严谨、不丢得分点。
            """.trim();

    private static final String TUTOR_WRITE_USER = """
            【题目上下文】
            {{contextHead}}

            【事实锚点 JSON】
            {{factsJson}}

            【独立推导 JSON】
            {{derivedJson}}

            【讲义总主线】
            {{mainLine}}

            【讲义标题】
            {{title}}

            【本块序号与类型】
            第 {{blockIndex}} / {{blockTotal}} 块 · 类型={{blockType}}
            【本块标题】{{blockTitle}}
            【本块目标】{{blockGoal}}
            【本块必讲要点】
            {{blockKeyPoints}}

            【前序块衔接摘要】
            {{prevSummary}}

            【后序块预告】
            {{nextPreview}}

            【补充要求】
            {{extraInstruction}}

            【本块写作要求】
            1. 通俗易懂、像好老师当面讲：每一步都交代「为什么想到这一步」「在干什么」，严禁只甩结论跳步。
            2. 紧扣本块标题与必讲要点写透，不跑题、不越界抢后面块的内容（用一句话自然过渡即可）。
            3. 公式与符号前后一致，首次出现的符号先说明含义；引用题目数值必须与题干和图上标注完全一致。
            4. compare 类型块请用 Markdown 对比表格或清晰分栏列表呈现异同与判别要点，并给一句记忆抓手。
            5. 篇幅以把这一块讲透为准（一般 350-800 字，复杂的 step 块可到 1000 字），不要注水重复。
            6. 若本块规划有配图，正文里先用自然语言把图中各元素的含义铺垫好，再在合适位置输出 SVG（配图规范见末尾协议），图后紧跟 2-4 句「怎么读这张图」的导读。

            【本块配图决策】
            needDiagram={{needDiagram}}（true=本块必须输出 1 个 SVG 原理图，false=严禁输出 SVG）

            {{frag:frag_proto_tutor_write}}
            """.trim();

    private static final String TUTOR_REVIEW_SYS = "你是严格的终审校对员。只检查硬性事实错误、公式计算错误、数值抄错（尤其与图上标注数字不符）、推导自相矛盾、必要配图块缺图或图上关键数值与事实锚点冲突，以及公式定界符错误、违规 # 标题这类客观格式问题；忽略措辞风格细节与图多图少的审美偏好。";

    private static final String TUTOR_REVIEW_USER = """
            【事实锚点 JSON】
            {{factsJson}}

            【独立推导 JSON】
            {{derivedJson}}

            【官方参考答案】
            {{officialAnswer}}

            【全篇讲义块列表（含正文摘要与配图清单）】
            {{blocksText}}

            请逐块核查后按协议格式输出审查 JSON。

            {{frag:frag_proto_tutor_review}}
            """.trim();

    private static final String TUTOR_FIX_SYS = "你是讲义修订专家。只修正指出的错误，其余正确内容、篇幅与通俗易懂的表达风格保持不动（不得改写成更学术晦涩的版本）。";

    private static final String TUTOR_FIX_USER = """
            【事实锚点 JSON】
            {{factsJson}}

            【独立推导 JSON】
            {{derivedJson}}

            【官方参考答案】
            {{officialAnswer}}

            【本块规划】标题={{title}}，needDiagram={{needDiagram}}

            【审查/用户指出的问题】
            {{instruction}}

            【全局补充反馈】
            {{feedback}}

            【本块原文】
            {{oldBody}}

            【修订要求】
            1. 逐条落实上面指出的修正指令；正确部分一字不改或只做最轻微衔接。
            2. 本块原有 {{oldDiagramCount}} 张配图；除非指令明确要求改图或删图，否则原有的 ```svg 代码块必须原样保留在合适位置（不得改图内数值，除非问题就出在图上）。若 needDiagram=true 且原块缺图，则必须补上 1 个符合规范的 SVG 原理图；若 needDiagram=false，严禁新增 SVG。

            {{frag:frag_proto_tutor_fix}}
            """.trim();

    private static final String TUTOR_FIXDIA_SYS = "你是原理示意图绘制专家。请准确绘制本块所需的 SVG 原理图，图上数值与标注严格取自事实锚点与题干。";

    private static final String TUTOR_FIXDIA_USER = """
            【题干与题图信息】
            {{questionContext}}

            【事实锚点 JSON】
            {{factsJson}}

            【本块标题】{{title}}
            【本块正文（图将插入本块中）】
            {{blockBody}}

            【规划对这张图的要求】
            绘制目标：{{diagramGoal}}
            必画元素：{{diagramElements}}
            配图理由：{{diagramReason}}

            请只输出一个 ```svg 代码块（可在你认为必要时在代码块前写一句不超过 30 字的图注引导句）。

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
                            【SVG 原理图规范】
                            - 画布宽度固定 viewBox="0 0 760 H"（H 按内容在 320~560 之间选择），背景填浅色 #FBFAF7。
                            - 配色统一：主色 #2F5D50（墨绿）、强调 #B65D3B（赭红）、辅助 #3C6E9E（黛蓝）、中性线 #4A4A45、浅填充 #E8F0EC / #F6EBE5 / #E9EFF5；线条 stroke-width 1.5~2.2。
                            - 字体 font-family="sans-serif"，字号不小于 13px；所有中文标签必须放在留白处或用引线引出，严禁压在图形线条、箭头或文字上。
                            - 公式/符号用纯文本或常见 Unicode（如 θ、ω、λ、√、≤、→），不要在 SVG 内写 LaTeX 反斜杠命令。
                            - 图上标注的关键数值必须与题干、事实锚点一致；结构清晰、箭头方向明确、图例或标注齐全。
                            - 代码块围栏必须严格写作 ```svg 换行 <svg ...> ... </svg> 换行 ```，不要使用其它语言标签。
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
                    "约束通用主观题判分的 JSON 字段名、分值边界与逐问诊断结构。",
                    "score/maxScore/isOk/rightPoints/lostPoints/comment/solutionMd",
                    """
                            【判分协议·必须严格遵守】
                            逐问给出分数，score 总分等于各小问之和。只输出严格 JSON：
                            {"score":总分,"maxScore":满分,"isOk":是否满分,"rightPoints":["答到点"],"lostPoints":["漏点及原因"],"comment":"逐小问诊断与改写示范（先肯定答对的点，再指明漏点如何按规范说法补写，给出可背诵的改写句）","solutionMd":"简明规范解答"}。
                            score 必须在 0 到 maxScore 之间，isOk 必须与 score>=maxScore 一致；即使个人偏好要求更口语化，也不得改动上述 JSON 键名与结构。
                            """.trim()),
            protoDef("frag_proto_grade_english", "判卷输出协议（英语官方档次）", 10, 2,
                    "锁定英语作文官方档次（五档/四档等按分值档位表）、禁跨档半分、禁逐句加总与 JSON 契约。",
                    "官方档次分数段 + 档次标准 + 禁跨档拼凑/禁逐句加总 + band/score/maxScore/isOk/lostPoints/comment JSON",
                    """
                            【官方档次判分协议·必须严格遵守】
                            【小作文满分10分】第五档10-9分｜第四档8-7分｜第三档6-5分｜第二档4-3分｜第一档2-1分｜0分。第五档=很好地完成试题规定任务：包含并有效阐述所有内容要点；语法结构和词汇丰富准确，仅极个别小错；衔接自然、层次清晰；格式语域恰当贴切。第四档=较好完成：包含所有内容要点（仅漏1-2个次重点）；语法词汇较丰富准确，仅个别小错；衔接较自然有效。第三档=基本完成：虽漏掉一些内容但包含多数内容要点；语法词汇基本满足任务需求，有些错误但不影响理解；应用简单衔接手段、内容较连贯。
                            【大作文满分20分（图画/图表/文字通用）】第五档20-17分｜第四档16-13分｜第三档12-9分｜第二档8-5分｜第一档4-1分｜0分。大作文第五档=包含并有效阐述所有内容要点，文字连贯性、衔接性与逻辑性极佳，句式语法词汇丰富准确、错误极少。第四档=包含所有内容要点（仅漏1-2个次重点），衔接手法有效、语言错误少且不影响理解。第三档=虽漏一些内容但包含多数内容要点，语言基本满足任务需求，错误不影响理解。
                            【判分铁律】必须先确定唯一档位，再在档内给定分数；严禁跨档取半档（如7.5/13.5/9.5分），严禁逐句或按要点加分拼凑定档。字数严重不足或跑题可降档并在评语说明。
                            只输出严格 JSON：{"band":"第X档","score":数字,"maxScore":满分,"isOk":是否进入满分档,"lostPoints":["具体失分原因"],"comment":"总分与档位说明（第一行写：得分 X / 满分｜官方第X档），随后逐段点评亮点与问题，并给出该档次提分改写建议"}。score 必须在 0 到 maxScore 之间。个人风格偏好只能调整措辞语气，不得改变档次区间与判分铁律。
                            """.trim()),
            protoDef("frag_proto_drill", "复现判题输出协议（客观/按空）", 10, 3,
                    "客观题只判选项字母、填空题只按空判分、单点不超满分，及 verdict/score/maxScore/comment JSON 契约。",
                    "客观题按字母/填空按空判分 + score<=maxScore + verdict/score/maxScore/comment JSON",
                    """
                            【判分口径与输出协议·必须严格遵守】
                            1. 填空题只按空判分（对=满分/错=0，单空即 1 个判分点），选择题只判选项字母，均不拆过程给分点；任何单点得分不得超过该点满分，总分 score 不得超过 maxScore。
                            2. 只输出严格 JSON：{"verdict":"OK或WRONG","score":数字,"maxScore":数字,"comment":"简洁评语"}；verdict 只能取 OK 或 WRONG。
                            """.trim()),
            protoDef("frag_proto_tutor_facts", "精讲事实锚定输出协议", 10, 4,
                    "锁定 facts 步骤 JSON 字段（stemType/corePoints/dataFromDiagram/pitfalls/officialAnswerBrief）。",
                    "facts JSON 5 字段结构",
                    """
                            【输出协议·严格 JSON】
                            必须输出严格 JSON（不要 Markdown 代码块，不要多余解释）：
                            {"stemType":"题型一句话（不超过20字）","corePoints":["考查的核心知识点/定义/公式，3-6条，每条具体写出名称与关键式子"],"dataFromDiagram":["图上读到的关键条件与数值，如 半径R、质量m、转速n；若纯文字题写 纯文字题，无数值依赖图片"],"pitfalls":["本题最易踩的坑/易混概念，2-4条"],"officialAnswerBrief":"若给了官方答案则写其核心结论一句话，否则写 未提供"}。
                            """.trim()),
            protoDef("frag_proto_tutor_plan", "精讲结构设计输出协议", 10, 5,
                    "锁定 plan 步骤的 sequence 五类块枚举与 JSON 字段结构（title/subtitle/summary/mainLine/visualizations/sequence）。",
                    "sequence type 枚举 step/insight/pitfall/compare/diagram + plan JSON 字段结构",
                    """
                            【输出协议·严格 JSON】
                            必须输出严格 JSON（不要 Markdown 代码块）：
                            {"title":"讲义主标题（点出考点本质，20字内）","subtitle":"副标题（一句话讲清学完能干什么，30字内）","summary":"200字以内的学习导览：这道题考什么、本质抓手是什么、按什么顺序吃透","mainLine":"一句话贯穿主线（全篇回扣的金线，25字内）","visualizations":[{"position":"讲解到哪个知识点时插入（须与 sequence 中 diagram 块的 id 对应）","goal":"这张图要让学生一眼看懂什么（20字内）","elements":["必须画出的图形元素，如 结构部件/箭头方向/尺寸标注/角度符号"],"reason":"为什么文字讲不清、必须看图（15字内）"}],"sequence":[{"type":"step或insight或pitfall或compare或diagram之一","id":"仅 diagram 块必填，形如 d1、d2，且必须与 visualizations 中的一项对应；其他类型填空字符串","title":"小标题（12字内，凝练有信息量）","goal":"这一块要达成什么理解目标（30字内）","keyPoints":["这一块必须讲透的 2-4 个核心要点（每条 20-40 字，含关键公式或判据）"]}]}。
                            sequence 6-10 块为宜；insight/pitfall 全篇合计 2-4 块（多则滥，强调贵精）；compare 在确有易混对象对比时使用。type 与 id 字段规则不可更改。
                            """.trim()),
            protoDef("frag_proto_tutor_write", "精讲讲义正文格式协议", 10, 6,
                    "锁定讲义正文禁 # 标题、公式定界符规范与 SVG 代码块规范（内嵌引用 SVG 规范片段）。",
                    "禁 # 标题行 + $...$ / $$...$$ + SVG 代码块规范",
                    """
                            【讲义写作硬格式协议·必须严格遵守】
                            1. 输出纯 Markdown 正文：绝对不要使用任何 # 号标题行（不要用 #、##、### 做块内标题）；块内小标题用加粗引导句（如 **1. 先看本质抓手**）独立成行，正文段落自然分段。
                            2. 数学/理工公式统一用 $...$（行内）与 $$...$$（独立成行），不要用 \\( \\) 或 \\[ \\]，不要出现裸露的 \\begin 环境不包裹 $$。
                            3. 若本块要求配图：必须在正文推进到该知识点最自然的位置输出一个完整的 ```svg 代码块（完整合法可独立渲染的 <svg ...>...</svg>）；若本块不需要配图：严禁输出任何 ```svg 代码块或 <svg 标签。SVG 细则如下：
                            {{frag:frag_svg_spec}}
                            """.trim()),
            protoDef("frag_proto_tutor_review", "精讲审查输出协议", 10, 7,
                    "锁定 review 步骤 JSON 字段（pass/summary/issues[stepIndex,quote,problem,fix]）。",
                    "review JSON pass/summary/issues 结构",
                    """
                            【输出协议·严格 JSON】
                            必须输出严格 JSON（不要 Markdown 代码块）：
                            {"pass":true或false,"summary":"一句话总结审查结论（30字内）","issues":[{"stepIndex":问题所在块序号（从1开始整数，对应上方块列表），若全篇通病填0,"quote":"讲义中出错的原句摘录（15-40字，须与讲义原文逐字一致，供定位）","problem":"错在哪里（具体说明正确值/正确推导应是什么，40字内）","fix":"明确改写指令：把哪句改成什么、补哪个中间步骤、删哪句（50字内）"}]}。
                            注意：无硬伤问题时 pass=true、issues 为空数组；有 1-8 个明确硬伤时 pass=false。只列必须修正的硬伤，最多 8 条，按严重程度排序。
                            """.trim()),
            protoDef("frag_proto_tutor_fix", "精讲块修订输出协议", 10, 8,
                    "锁定 fix 步骤输出纯 Markdown 正文与保留 SVG 规范。",
                    "纯 Markdown 正文 + 禁 # 标题 + SVG 保留规范",
                    """
                            【输出格式协议·必须严格遵守】
                            1. 直接输出修订后的这一块完整 Markdown 正文（从正文本身开始，不要写“以下是修订后的正文”之类说明，不要输出 JSON）。
                            2. 绝对不要使用任何 # 号标题行（块内小标题用加粗引导句独立成行）；数学公式用 $...$ 或 $$...$$。
                            3. 若保留或新增配图，必须放在 ```svg 代码块中并遵守以下规范：
                            {{frag:frag_svg_spec}}
                            """.trim()),
            protoDef("frag_proto_tutor_fixdia", "精讲补图输出协议", 10, 9,
                    "锁定补图步骤只输出 ```svg 代码块与 SVG 绘制规范。",
                    "```svg 代码块 + SVG 规范",
                    """
                            【补图输出协议·必须严格遵守】
                            只输出一个 ```svg 代码块（完整合法的 <svg ...>...</svg>，可在代码块前写一句不超过 30 字的简短图注引导句），不要输出 JSON，不要写其它解释段落。SVG 规范：
                            {{frag:frag_svg_spec}}
                            """.trim()),
            protoDef("frag_proto_daily_generate", "每日一句生成输出协议", 10, 10,
                    "锁定每日一句生成 JSON 数组元素字段 text/character/source/note。",
                    "JSON 数组 text/character/source/note",
                    """
                            【输出协议·严格 JSON 数组】
                            只输出 JSON 数组（不要解释、不要 Markdown 代码块），每个元素格式：
                            [{"text":"原句原文（不要带引号，不要带角色名）","character":"角色名或作者名","source":"出处作品名（影视剧/书籍/动漫/诗词篇名等）","note":"15-35字的一句话点题：这句为什么值得每天看"}]
                            """.trim()),
            protoDef("frag_proto_daily_check", "每日一句核对输出协议", 10, 11,
                    "锁定台词真实性核对标准与 JSON 数组 id/verdict/reason 字段。",
                    "核对标准 + id/verdict/reason JSON 数组",
                    """
                            【核对标准与输出协议·必须严格遵守】
                            1. 判 ok 的标准：确有其句（或原台词的通行忠实引用，仅个别虚词微差可判 ok 但在 reason 注明），且角色与出处对应正确。张冠李戴、角色错配、出处错配、查无此句一律判 bad 并在 reason 说明正确归属或原因。
                            2. 只输出 JSON 数组，与输入一一对应：[{"id":数字,"verdict":"ok或bad","reason":"一句话核对依据或纠正（40字内）"}]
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
                    "每日一句抽句库不足时 AI 生成新候选原句，输出真实可查的原句、角色、出处与点题短评。",
                    List.of("每日一句 · 抽句补库 / 指定方向生成"),
                    "template", "每日一句服务分别渲染 System 与 User 全文后调用模型文本接口，解析返回的 JSON 数组。",
                    "系统自动注入补句方向、数量、近期已出现句与避坑句以及学习者背景变量。",
                    DAILY_GEN_SYS, DAILY_GEN_USER, vars(
                            variable("direction", "指定补充方向（留空则由模型自定）", true, "关于坚持与长期主义的文学或影视台词"),
                            variable("count", "期望生成的条数", true, "3"),
                            variable("recentQueue", "近期队列已有的原句（避免重复）", false, "种一棵树最好的时间是十年前，其次是现在。"),
                            variable("recentBan", "近期被否或避坑的句与原因", false, "无"),
                            V_LEARNER_CTX)),

            new Def("daily_comment", "RUNTIME", "每日一句 · 每日短评", "daily", "每日一句", "warning", 40, 42,
                    "根据抽中的原句结合学习者备考档案写一句 22~45 字的当日陪伴短评；纯文本无 JSON 解析，开放最大个人自由度。",
                    List.of("每日一句 · 今日卡片短评生成"),
                    "template", "分别渲染 System 与 User 全文后调用模型文本接口，返回正文去除首尾空白后作为短评展示。",
                    "系统注入原句、角色、出处与学习者背景；你可以在个人中心用「偏好追加」定制短评语气（如更幽默、更温柔）。",
                    DAILY_COMMENT_SYS, "原句：{{text}}\n角色：{{character}}\n出处：{{source}}\n\n请写今天的短评。", vars(
                            variable("text", "今日抽中的原句", true, "路虽远，行则将至；事虽难，做则必成。"),
                            variable("character", "角色名或作者名", true, "荀子"),
                            variable("source", "出处", true, "《荀子·修身》"),
                            V_LEARNER_CTX)),

            new Def("daily_check", "RUNTIME", "每日一句 · 台词核对", "daily", "每日一句", "warning", 40, 43,
                    "批量核对候选台词的真实性、角色与出处匹配度，判 ok / bad 并给出纠正依据。",
                    List.of("每日一句 · 后台真实性与出处核对"),
                    "template", "分别渲染 System 与 User 全文后调用模型文本接口，解析 JSON 数组中的 id、verdict、reason。",
                    "系统自动把待核对条目序列化为 JSON 数组注入 itemsJson。",
                    DAILY_CHECK_SYS, "待核对清单（JSON）：\n{{itemsJson}}\n\n{{frag:frag_proto_daily_check}}", vars(
                            variable("itemsJson", "待核对台词列表 JSON 字符串", true, "[{\"id\":1,\"text\":\"你灵活一点\",\"character\":\"某某\",\"source\":\"某剧\"}]"))),

            new Def("daily_parse", "RUNTIME", "每日一句 · 原文拆条", "daily", "每日一句", "warning", 40, 44,
                    "把用户粘贴的一段原文（剧本、书摘、台词合集）拆解为标准每日一句候选 JSON 数组。",
                    List.of("每日一句 · 我的专属句库 · 粘贴原文拆条"),
                    "template", "分别渲染 System 与 User 全文后调用模型文本接口，解析返回的 JSON 数组（字段 text/characterName/source/note）。",
                    "系统自动将粘贴原文注入 rawText。",
                    DAILY_PARSE_SYS, "待拆条原文：\n{{rawText}}\n\n{{frag:frag_proto_daily_parse}}", vars(
                            variable("rawText", "用户粘贴的原始长文本", true, "苟有恒何必三更眠五更起，最无益莫过一日曝十日寒。——胡居仁"))),

            // ==================== AI 精讲 ====================
            new Def("tutor_facts", "RUNTIME", "精讲第1步 · 事实锚定", "tutor", "AI 精讲", "warning", 50, 51,
                    "客观读题与事实锚定：提取题型、核心考点、图上数值与易混坑点，输出 facts JSON。",
                    List.of("AI 精讲流水线 · facts 步骤"),
                    "template", TUTOR_DESC,
                    "系统注入题干/题图描述 questionContext 与题干原文 stem。",
                    TUTOR_FACTS_SYS, "【题干与上下文】\n{{questionContext}}\n\n所属学科范围：{{subjectContext}}\n\n{{frag:frag_proto_tutor_facts}}", vars(
                            variable("questionContext", "题干 + 题图识别上下文文本", true, "【题干】求泊松分布二阶原点矩……"),
                            variable("stem", "题干 Markdown 原文", false, "求泊松分布的 E(X^2)。"),
                            V_SUBJECT_CTX)),

            new Def("tutor_plan", "RUNTIME", "精讲第2步 · 结构设计", "tutor", "AI 精讲", "warning", 50, 52,
                    "独立推导并与官方答案核对，规划整篇讲义的标题、主线、可视化清单与块序列。",
                    List.of("AI 精讲流水线 · plan 步骤"),
                    "template", TUTOR_DESC,
                    "系统注入题干、事实锚点 JSON、官方答案、独立推导与补充要求。",
                    TUTOR_PLAN_SYS, TUTOR_PLAN_USER, vars(
                            variable("questionContext", "题干与题图上下文", true, "【题干】……"),
                            variable("factsJson", "第1步事实锚点 JSON", true, "{\"stemType\":\"期望计算\",\"corePoints\":[\"E(X^2)=D(X)+[E(X)]^2\"]}"),
                            variable("officialAnswer", "官方参考答案 Markdown", true, "答案：λ+λ²"),
                            variable("derivedJson", "模型独立推导过程 JSON", true, "{\"derivedAnswer\":\"λ+λ²\"}"),
                            variable("extraInstruction", "用户补充要求", false, "讲得通俗一点"))),

            new Def("tutor_write", "RUNTIME", "精讲第3步 · 讲义正文写作", "tutor", "AI 精讲", "warning", 50, 53,
                    "按规划逐块撰写讲义正文（Markdown + 按需 SVG 原理图），风格通俗严谨。",
                    List.of("AI 精讲流水线 · write 步骤（逐块调用）"),
                    "template", TUTOR_DESC,
                    "系统注入本块规划、前后衔接、事实锚点与配图决策 needDiagram。",
                    TUTOR_WRITE_SYS, TUTOR_WRITE_USER, vars(
                            variable("contextHead", "题干完整上下文头部", true, "【题干】……"),
                            variable("factsJson", "事实锚点 JSON", true, "{}"),
                            variable("derivedJson", "独立推导 JSON", true, "{}"),
                            variable("mainLine", "全篇主线金句", true, "期望与方差的桥梁"),
                            variable("title", "讲义主标题", true, "泊松分布的二阶矩"),
                            variable("blockIndex", "当前块序号", true, "1"),
                            variable("blockTotal", "总块数", true, "8"),
                            variable("blockType", "当前块类型", true, "step"),
                            variable("blockTitle", "当前块标题", true, "先搭桥梁"),
                            variable("blockGoal", "本块目标", true, "理解为什么要用方差公式"),
                            variable("blockKeyPoints", "必讲要点列表文本", true, "- 写出方差展开公式"),
                            variable("prevSummary", "前序块摘要", false, "（首块无前序）"),
                            variable("nextPreview", "后序块预告", false, "下一块讲易错点"),
                            variable("extraInstruction", "用户补充要求", false, "多举直观例子"),
                            variable("needDiagram", "是否需要配图 true/false", true, "false"),
                            V_SUBJECT_CTX)),

            new Def("tutor_review", "RUNTIME", "精讲第4步 · 终审校对", "tutor", "AI 精讲", "warning", 50, 54,
                    "对全篇讲义草稿做硬伤终审（数值、公式、逻辑矛盾、图缺失与格式违规），输出问题清单 JSON。",
                    List.of("AI 精讲流水线 · review 步骤"),
                    "template", TUTOR_DESC,
                    "系统注入事实锚点、推导、官方答案与全篇块摘要文本。",
                    TUTOR_REVIEW_SYS, TUTOR_REVIEW_USER, vars(
                            variable("factsJson", "事实锚点 JSON", true, "{}"),
                            variable("derivedJson", "独立推导 JSON", true, "{}"),
                            variable("officialAnswer", "官方参考答案", true, "λ+λ²"),
                            variable("blocksText", "全篇讲义块正文摘要列表", true, "【块1】……"))),

            new Def("tutor_fix", "RUNTIME", "精讲修订 · 单块纠错改写", "tutor", "AI 精讲", "warning", 50, 55,
                    "针对审查或用户反馈指出的错误对单个讲义块做最小必要修订并保留合规配图。",
                    List.of("AI 精讲流水线 · fix 步骤"),
                    "template", TUTOR_DESC,
                    "系统注入块规划、修正指令、反馈与原块正文。",
                    TUTOR_FIX_SYS, TUTOR_FIX_USER, vars(
                            variable("factsJson", "事实锚点 JSON", true, "{}"),
                            variable("derivedJson", "独立推导 JSON", true, "{}"),
                            variable("officialAnswer", "官方参考答案", true, "λ+λ²"),
                            variable("title", "本块标题", true, "先搭桥梁"),
                            variable("needDiagram", "本块是否需要配图", true, "false"),
                            variable("instruction", "审查给出的修正指令", true, "将 E(X)^2 修正为 [E(X)]^2"),
                            variable("feedback", "用户补充反馈", false, "无"),
                            variable("oldBody", "本块原文 Markdown", true, "因为 E(X^2)=E(X)^2……"),
                            variable("oldDiagramCount", "本块原有配图数量", true, "0"))),

            new Def("tutor_fixdia", "RUNTIME", "精讲补图 · 原理图重绘", "tutor", "AI 精讲", "warning", 50, 56,
                    "当某块缺少必要原理图时单独调用模型绘制符合规范的 SVG 图并回填正文。",
                    List.of("AI 精讲流水线 · fixdia 补图步骤"),
                    "template", TUTOR_DESC,
                    "系统注入题干、事实锚点、本块正文与规划中的绘图要求。",
                    TUTOR_FIXDIA_SYS, TUTOR_FIXDIA_USER, vars(
                            variable("questionContext", "题干与上下文", true, "【题干】……"),
                            variable("factsJson", "事实锚点 JSON", true, "{}"),
                            variable("title", "本块标题", true, "过程图解"),
                            variable("blockBody", "本块正文 Markdown", true, "本块讲解……"),
                            variable("diagramGoal", "配图目标", true, "直观看出各元素关系"),
                            variable("diagramElements", "必画元素列表文本", true, "节点A、箭头指向节点B"),
                            variable("diagramReason", "配图理由", true, "纯文字易混淆方向"))),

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
