package com.kaoyan.studio.modules.study;

import java.util.*;

/**
 * 考点索引纵轴「大纲主章」自动归类器。
 * 纯函数实时计算，不落静态索引表：新题入库只要带 chapter_name 或题干即可自动归入对应主章。
 * 规则按优先级从上到下匹配：具体专业章在前，带通用后缀词（如「时间复杂度」）的章靠后；
 * 先匹配细考点标签 chapter_name，标签未命中再用题干前 500 字按最长关键词兜底，最后落入「综合与交叉考点」。
 */
public final class KpChapterClassifier {
    private KpChapterClassifier() {}

    private record Rule(String name, List<String> kws) {}

    private static final Map<String, List<Rule>> RULES = new HashMap<>();
    public static final String FALLBACK_GROUP = "综合与交叉考点";

    private static void reg(String book, Object... pairs) {
        List<Rule> list = new ArrayList<>();
        for (int i = 0; i < pairs.length; i += 2) {
            String name = (String) pairs[i];
            @SuppressWarnings("unchecked")
            List<String> kws = (List<String>) pairs[i + 1];
            list.add(new Rule(name, kws));
        }
        RULES.put(book, list);
    }

    static {
        reg("math-gs",
            "二重积分", List.of("二重积分", "积分次序", "积分区域", "极坐标"),
            "多元函数微分学", List.of("二阶混合偏导", "偏微分方程", "偏导", "全微分", "多元", "二元函数极值", "二元极值", "条件极值", "拉格朗日乘数", "Hessian", "驻点族"),
            "定积分的应用", List.of("旋转体", "容积", "面积", "弧长", "侧面积", "抽水", "做功", "质心", "形心", "压力", "微元法"),
            "一元函数积分学", List.of("变限积分", "定积分", "不定积分", "反常积分", "原函数", "积分", "有理函数"),
            "常微分方程", List.of("常系数齐次", "常系数非齐次", "微分方程", "ODE", "一阶线性方程", "一阶方程", "可降阶", "通解", "特解", "特征根"),
            "微分中值定理与导数应用", List.of("中值定理", "罗尔", "拉格朗日", "泰勒", "洛必达", "不等式", "单调", "凹凸", "拐点", "极值", "最值", "曲率", "导数应用", "围栏", "方程根", "零点"),
            "一元函数微分学", List.of("高阶导", "隐函数", "复合函数求导", "反函数导", "导数定义", "变化率", "求导", "导数", "微分", "参数方程", "切线", "法线"),
            "函数、极限与连续", List.of("函数方程", "极限", "间断", "连续", "收敛", "无穷小", "渐近线", "夹逼", "数列")
        );
        reg("math-xd",
            "二次型", List.of("二次型", "规范形", "标准形", "正定", "惯性", "合同", "正交变换"),
            "特征值与相似对角化", List.of("相似对角化", "特征值", "特征向量", "实对称", "对角化", "相似", "正交相似", "AP=PB"),
            "线性方程组", List.of("线性方程组", "方程组", "基础解系", "解的结构", "解空间", "无解", "AᵀAx"),
            "向量", List.of("向量组", "极大无关组", "线性无关", "线性相关", "线性表出", "向量", "施密特"),
            "行列式", List.of("行列式", "余子式", "克拉默"),
            "矩阵", List.of("伴随", "初等矩阵", "逆矩阵", "分块矩阵", "矩阵方程", "矩阵的秩", "矩阵秩", "矩阵", "可交换", "秩")
        );
        reg("ds",
            "串", List.of("KMP", "模式匹配", "next 数组", "next数组", "串匹配"),
            "树与二叉树", List.of("平衡二叉", "二叉排序", "二叉搜索", "哈夫曼", "完全二叉", "线索二叉", "二叉树", "树的", "森林", "中序", "先序", "后序", "层序", "孩子兄弟", "WPL", "树高", "叶子结点", "度为"),
            "图", List.of("AOE", "AOV", "DAG", "最短路径", "Dijkstra", "Floyd", "拓扑", "关键路径", "生成树", "Prim", "Kruskal", "邻接", "强连通", "有向图", "无向图", "图基本", "图的", "深度优先", "广度优先", "DFS", "BFS", "图遍历"),
            "栈、队列与数组", List.of("后缀表达式", "前缀表达式", "栈", "队列", "数组", "递归", "稀疏矩阵", "矩阵压缩", "共享栈"),
            "排序", List.of("排序", "快速排", "归并", "希尔", "冒泡", "基数排", "败者树", "置换选择", "堆", "折半插入", "直接插入"),
            "查找", List.of("散列", "哈希", "Hash", "折半", "二分查找", "分块查找", "B+树", "B树", "B 树", "红黑树", "查找", "平衡树"),
            "线性表", List.of("顺序表", "单链表", "双链表", "循环链表", "链表", "线性表", "结点插入", "指针修改"),
            "绪论与时间复杂度", List.of("时间复杂度", "空间复杂度", "复杂度", "程序段")
        );
        reg("co",
            "计算机系统概述", List.of("并行处理", "诺依曼", "性能指标", "计算机性能", "系统层次", "CPI", "MIPS", "主频", "机器字长", "吞吐量"),
            "数据的表示与运算", List.of("IEEE754", "补码", "原码", "反码", "移码", "浮点", "定点", "溢出", "海明", "校验", "ALU", "加法器", "移位", "无符号", "有符号", "对齐", "小端", "大端", "截断", "符号扩展", "乘法"),
            "存储系统", List.of("请求分页", "缺页", "MMU", "Cache", "组相联", "直接映射", "全相联", "命中率", "局部性", "虚拟存储", "TLB", "SRAM", "DRAM", "闪存", "Flash", "存储器", "主存", "交叉存储", "多模块存储", "半导体存储"),
            "指令系统", List.of("改变控制流", "控制流指令", "转移指令", "指令格式", "寻址方式", "指令集", "CISC", "RISC", "扩展操作码", "指令系统", "寻址范围"),
            "输入输出系统", List.of("中断", "DMA", "I/O", "IO端口", "通道", "外设", "显示器", "输入输出"),
            "总线", List.of("总线"),
            "中央处理器", List.of("程序转换", "机器级代码", "流水线", "数据通路", "微程序", "微指令", "硬布线", "控制器", "指令周期", "机器周期", "冒险", "CPU", "寄存器", "时钟", "取指")
        );
        reg("os",
            "操作系统概述", List.of("虚拟机", "中断处理", "系统调用", "用户态", "核心态", "内核态", "特权指令", "微内核", "引导", "操作系统", "多道程序", "并发性", "虚拟性", "时钟中断", "中断vs", "异常"),
            "进程与线程", List.of("死锁", "银行家", "信号量", "管程", "PV", "临界区", "互斥", "同步", "进程状态", "进程调度", "作业调度", "调度算法", "周转", "时间片", "线程", "进程", "上下文切换", "生产者", "哲学家", "读者写者", "作业"),
            "内存管理", List.of("伙伴算法", "伙伴系统", "动态分区", "页面置换", "LRU", "FIFO", "Clock", "缺页", "页表", "TLB", "分页", "分段", "段页式", "虚拟内存", "虚拟存储", "内存", "碎片", "抖动", "工作集", "地址变换"),
            "文件管理", List.of("索引分配", "链接分配", "连续分配", "索引节点", "inode", "FCB", "目录", "文件物理结构", "文件系统", "文件", "位图", "空闲块", "硬链接", "软链接"),
            "输入输出管理", List.of("键盘", "鼠标", "设备独立性", "驱动", "磁盘调度", "SCAN", "电梯算法", "SPOOLing", "缓冲", "设备", "I/O", "RAID", "磁盘", "磁道", "扇区")
        );
        reg("net",
            "物理层", List.of("电路交换", "报文交换", "分组交换", "奈奎斯特", "香农", "信噪比", "码元", "波特", "调制", "曼彻斯特", "多路复用", "CDMA", "FDM", "TDM", "光纤", "双绞线", "中继器", "集线器", "物理层"),
            "数据链路层", List.of("CSMA", "争用期", "最短帧", "以太网", "交换机", "VLAN", "PPP", "CRC", "检错", "差错", "停止等待", "GBN", "选择重传", "后退", "滑动窗口", "数据链路", "网桥", "MAC", "帧", "透明传输", "介质访问", "冲突域", "广播域", "HDLC", "比特填充"),
            "网络层", List.of("子网", "CIDR", "掩码", "IPv4", "IPv6", "NAT", "ARP", "ICMP", "RIP", "OSPF", "BGP", "路由", "路由器", "IP", "分片", "MTU", "前缀匹配", "网络层", "DHCP", "网关", "虚电路", "数据报"),
            "传输层", List.of("三次握手", "四次挥手", "拥塞", "慢开始", "快重传", "快恢复", "TCP", "UDP", "端口", "报文段", "流量控制", "传输层", "运输层", "可靠传输"),
            "应用层", List.of("DNS", "域名", "HTTP", "HTTPS", "FTP", "SMTP", "POP3", "IMAP", "WWW", "邮件", "应用层", "Cookie", "URL", "应用模型", "P2P"),
            "体系结构", List.of("OSI", "TCP/IP", "参考模型", "体系结构", "分层", "协议", "服务", "接口", "时延", "RTT", "带宽", "网络性能", "吞吐量", "利用率")
        );
    }

    public static String classify(String book, String chapterName, String stemMd) {
        List<Rule> rules = RULES.getOrDefault(book, List.of());
        String label = chapterName == null ? "" : chapterName.toLowerCase(Locale.ROOT);
        for (Rule r : rules) {
            for (String kw : r.kws()) {
                if (!kw.isEmpty() && label.contains(kw.toLowerCase(Locale.ROOT))) return r.name();
            }
        }
        String st = (stemMd == null ? "" : stemMd);
        if (st.length() > 500) st = st.substring(0, 500);
        st = st.toLowerCase(Locale.ROOT);
        String best = FALLBACK_GROUP;
        int bestLen = 0;
        for (Rule r : rules) {
            for (String kw : r.kws()) {
                if (kw.length() > bestLen && !kw.isEmpty() && st.contains(kw.toLowerCase(Locale.ROOT))) {
                    best = r.name();
                    bestLen = kw.length();
                }
            }
        }
        return best;
    }

    /** 大纲顺序权重（数值越小越靠前），用于前端「大纲顺序」排序 */
    public static int orderOf(String book, String groupName) {
        List<Rule> rules = RULES.getOrDefault(book, List.of());
        for (int i = 0; i < rules.size(); i++) {
            if (rules.get(i).name().equals(groupName)) return i;
        }
        return rules.size() + 100;
    }
}
