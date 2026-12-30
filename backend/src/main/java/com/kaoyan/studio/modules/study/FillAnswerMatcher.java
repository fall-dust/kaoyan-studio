package com.kaoyan.studio.modules.study;

import java.util.*;

/**
 * 填空题单空等价判定（包内纯函数，供 StudyService.blankMatch 唯一调用）：
 * - 先做安全的文本规范化（去 $、\dfrac/\tfrac 归一为 \frac、Unicode 减号/不等号、单位修饰、\left/\right）；
 * - 再尝试区间/不等式链等价（严格核对开闭）与数学表达式等价（LaTeX 递归下降 AST + 固定种子多点数值验证）；
 * - 任意积分常数 C_i 支持排列换序；解析失败只回退规范化字符串全等，绝不剥括号模糊判等，防止把不同分母误判相等。
 */
final class FillAnswerMatcher {
    private FillAnswerMatcher() {}

    private static final long SAMPLE_SEED = 20261230L;
    private static final double TOL_REL = 1e-7;
    private static final Set<String> FUNCTIONS = Set.of(
            "sin", "cos", "tan", "cot", "sec", "csc", "ln", "log", "exp", "arcsin", "arccos", "arctan");
    private static final String[] BARE_FUNC_NAMES = {"arcsin", "arccos", "arctan", "sin", "cos", "tan", "log", "exp", "ln"};

    static boolean matches(String rawUa, String rawSa) {
        String a = preClean(rawUa);
        String b = preClean(rawSa);
        if (a.isEmpty() || b.isEmpty()) return false;

        String ca = compact(a);
        String cb = compact(b);
        if (ca.equals(cb)) return true;

        // 区间 / 不等式链专项（优先级高于普通表达式，避免把区间两端点当成逗号表达式）
        IntervalSpec ia = tryParseInterval(a);
        IntervalSpec ib = tryParseInterval(b);
        if (ia != null || ib != null) {
            if (ia == null || ib == null) return false;
            return ia.loClosed == ib.loClosed && ia.hiClosed == ib.hiClosed
                    && exprsEqual(ia.lo, ib.lo) && exprsEqual(ia.hi, ib.hi);
        }

        // 等式处理：两边同含单个顶层 = 时比较 (lhs-rhs)；仅一边为简单变量=时比较右侧
        int eqA = topLevelEquals(a);
        int eqB = topLevelEquals(b);
        if (eqA >= 0 || eqB >= 0) {
            if (eqA < 0 || eqB < 0) {
                String eqSide = eqA >= 0 ? a : b;
                String other = eqA >= 0 ? b : a;
                int pos = eqA >= 0 ? eqA : eqB;
                String lhs = eqSide.substring(0, pos).trim();
                String rhs = eqSide.substring(pos + 1).trim();
                if (!lhs.matches("[a-z](_[0-9]+)?")) return false;
                Expr e1 = parseSafe(rhs);
                Expr e2 = parseSafe(other);
                return e1 != null && e2 != null && exprsEqual(e1, e2);
            }
            if (countTopLevelEquals(a) != 1 || countTopLevelEquals(b) != 1) return false; // 多个等号不在本口径内
            Expr e1 = parseSafe("(" + a.substring(0, eqA) + ")-(" + a.substring(eqA + 1) + ")");
            Expr e2 = parseSafe("(" + b.substring(0, eqB) + ")-(" + b.substring(eqB + 1) + ")");
            return e1 != null && e2 != null && exprsEqual(e1, e2);
        }

        Expr ea = parseSafe(a);
        Expr eb = parseSafe(b);
        if (ea == null || eb == null) return false;
        return exprsEqual(ea, eb);
    }

    private static String preClean(String s) {
        if (s == null) return "";
        String t = s.replaceAll("(?is)<[^>]+>", "")
                .replace("**", "")
                .replace("\u2212", "-").replace("\u2013", "-").replace("\u2014", "-")
                .replace("≤", "\\le").replace("≥", "\\ge").replace("≠", "\\ne")
                .replace("π", "\\pi").replace("∞", "\\infty")
                .replace("×", "*").replace("÷", "/")
                .replace("（", "(").replace("）", ")").replace("，", ",").replace("．", ".")
                .toLowerCase(Locale.ROOT);
        t = t.replace("$", "")
                .replace("\\dfrac", "\\frac").replace("\\tfrac", "\\frac")
                .replace("\\left", "").replace("\\right", "")
                .replace("\\leq", "\\le").replace("\\geq", "\\ge")
                .replace("\\le", "<=").replace("\\ge", ">=")
                .replace("\\cdot", "*").replace("\\times", "*").replace("\\div", "/")
                .replace("\\qquad", " ").replace("\\quad", " ")
                .replace("\\,", "").replace("\\;", "").replace("\\!", "");
        t = t.replaceAll("\\\\(?:mathrm|text|mathbf|mbox)\\s*\\{[^{}]*\\}", "");
        t = t.replaceAll("\\s+", " ").trim();
        while (t.endsWith("。") || t.endsWith(".")) t = t.substring(0, t.length() - 1).trim();
        return t;
    }

    private static String compact(String s) {
        return s.replaceAll("\\s+", "");
    }

    /** 顶层 = 的位置（忽略 <= / >= 内的 =），不存在返回 -1。 */
    private static int topLevelEquals(String s) {
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(' || c == '{' || c == '[') depth++;
            else if (c == ')' || c == '}' || c == ']') depth--;
            else if (c == '=' && depth == 0) {
                char prev = i > 0 ? s.charAt(i - 1) : ' ';
                if (prev != '<' && prev != '>') return i;
            }
        }
        return -1;
    }

    private static int countTopLevelEquals(String s) {
        int count = 0;
        int pos = 0;
        while (pos < s.length()) {
            int idx = topLevelEquals(s.substring(pos));
            if (idx < 0) break;
            count++;
            pos += idx + 1;
        }
        return count;
    }

    // ---------------- 区间 / 不等式链 ----------------

    private record IntervalSpec(Expr lo, Expr hi, boolean loClosed, boolean hiClosed) {}

    private static IntervalSpec tryParseInterval(String s) {
        String t = s.replaceAll("\\s+", "");
        if (t.length() < 5) return null;
        char first = t.charAt(0);
        char last = t.charAt(t.length() - 1);
        // 方括号/圆括号区间 [a,b] (a,b)
        if ((first == '[' || first == '(') && (last == ']' || last == ')')) {
            String inner = t.substring(1, t.length() - 1);
            int comma = topLevelComma(inner);
            if (comma <= 0 || comma >= inner.length() - 1) return null;
            if (topLevelComma(inner.substring(comma + 1)) >= 0) return null;
            Expr lo = parseSafe(inner.substring(0, comma));
            Expr hi = parseSafe(inner.substring(comma + 1));
            if (lo == null || hi == null) return null;
            if (!isConstantEndpoint(lo) || !isConstantEndpoint(hi)) return null;
            return new IntervalSpec(lo, hi, first == '[', last == ']');
        }
        // 链式不等式 lo < v < hi（<= / >= 已归一）
        int[] op1 = findTopLevelCmp(t, 0);
        if (op1 == null) return null;
        int varStart = op1[1];
        int[] op2 = findTopLevelCmp(t, varStart);
        if (op2 == null) return null;
        if (findTopLevelCmp(t, op2[1]) != null) return null;
        String loStr = t.substring(0, op1[0]);
        String varName = t.substring(op1[1], op2[0]);
        String hiStr = t.substring(op2[1]);
        if (!varName.matches("[a-z](_?[0-9]+)?")) return null;
        Expr loE = parseSafe(loStr);
        Expr hiE = parseSafe(hiStr);
        if (loE == null || hiE == null || !isConstantEndpoint(loE) || !isConstantEndpoint(hiE)) return null;

        String sym1 = t.substring(op1[0], op1[1]);
        String sym2 = t.substring(op2[0], op2[1]);
        // 统一成 lo (<=|<) v (<=|<) hi
        if (sym1.startsWith(">")) { // 反向不等式链如 2 > p > 0 或 2 >= p >= 0
            boolean loClosed = sym2.equals(">=");
            boolean hiClosed = sym1.equals(">=");
            return new IntervalSpec(hiE, loE, loClosed, hiClosed);
        }
        boolean loClosed = sym1.equals("<=");
        boolean hiClosed = sym2.equals("<=");
        return new IntervalSpec(loE, hiE, loClosed, hiClosed);
    }

    private static boolean isConstantEndpoint(Expr e) {
        return e.vars().isEmpty();
    }

    /** 返回 {符号起点, 符号终点}，找不到返回 null。 */
    private static int[] findTopLevelCmp(String s, int from) {
        int depth = 0;
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(' || c == '{' || c == '[') depth++;
            else if (c == ')' || c == '}' || c == ']') depth--;
            else if (depth == 0 && (c == '<' || c == '>')) {
                if (i + 1 < s.length() && s.charAt(i + 1) == '=') return new int[]{i, i + 2};
                return new int[]{i, i + 1};
            }
        }
        return null;
    }

    private static int topLevelComma(String s) {
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(' || c == '{' || c == '[') depth++;
            else if (c == ')' || c == '}' || c == ']') depth--;
            else if (c == ',' && depth == 0) return i;
        }
        return -1;
    }

    // ---------------- 表达式等价核心 ----------------

    private static Expr parseSafe(String s) {
        try {
            List<Tok> toks = tokenize(s);
            if (toks.isEmpty()) return null;
            Parser p = new Parser(toks);
            Expr e = p.parseExpr();
            if (p.pos != toks.size()) return null;
            return e;
        } catch (Exception ex) {
            return null;
        }
    }

    private static boolean exprsEqual(Expr a, Expr b) {
        Set<String> allVars = new TreeSet<>();
        allVars.addAll(a.vars());
        allVars.addAll(b.vars());

        if (allVars.isEmpty()) {
            Double va = safeEval(a, Map.of());
            Double vb = safeEval(b, Map.of());
            return va != null && vb != null && close(va, vb);
        }

        // 任意积分常数排列（如 C_1 cos x + C_2 sin x vs C_3 cos x + C_1 sin x 的积分常数重排）
        List<String> cA = sortedCConsts(a.vars());
        List<String> cB = sortedCConsts(b.vars());
        if (cA.size() >= 2 && cA.size() <= 4 && cA.size() == cB.size()) {
            Boolean permOk = checkConstantPermutation(a, b, cA, cB);
            if (permOk != null) return permOk;
        }

        // 普通随机多点采样验证（固定种子，结果确定）
        Random rnd = new Random(SAMPLE_SEED);
        List<Map<String, Double>> samples = generateSamples(allVars, rnd, 45);
        int valid = 0;
        for (Map<String, Double> env : samples) {
            Double va = safeEval(a, env);
            Double vb = safeEval(b, env);
            if (va == null || vb == null) continue;
            if (!close(va, vb)) return false;
            valid++;
            if (valid >= 10) return true;
        }
        return valid >= 5;
    }

    private static List<String> sortedCConsts(Set<String> vars) {
        List<String> out = new ArrayList<>();
        for (String v : vars) if (v.matches("c(_?[0-9]+)?")) out.add(v);
        Collections.sort(out);
        return out;
    }

    /** 返回 null 表示非线性常数不适用基向量法；否则返回排列匹配结论。 */
    private static Boolean checkConstantPermutation(Expr a, Expr b, List<String> cA, List<String> cB) {
        Set<String> otherSet = new TreeSet<>(a.vars());
        otherSet.addAll(b.vars());
        otherSet.removeAll(cA);
        List<String> otherVars = new ArrayList<>(otherSet);
        Random rnd = new Random(SAMPLE_SEED);
        List<Map<String, Double>> pts = generateSamples(new TreeSet<>(otherVars), rnd, 10);
        if (pts.size() < 6) return false;

        List<double[]> baseA = new ArrayList<>();
        List<double[]> baseB = new ArrayList<>();
        for (int i = 0; i < cA.size(); i++) baseA.add(new double[pts.size()]);
        for (int i = 0; i < cB.size(); i++) baseB.add(new double[pts.size()]);
        double[] base0A = new double[pts.size()];
        double[] base0B = new double[pts.size()];

        for (int p = 0; p < pts.size(); p++) {
            Map<String, Double> env = new HashMap<>(pts.get(p));
            for (String c : cA) env.put(c, 0.0);
            Double b0a = safeEval(a, env);
            env = new HashMap<>(env);
            for (String c : cB) env.put(c, 0.0);
            Double b0b = safeEval(b, env);
            if (b0a == null || b0b == null || !close(b0a, b0b)) return false;
            base0A[p] = b0a;
            base0B[p] = b0b;

            for (int i = 0; i < cA.size(); i++) {
                Map<String, Double> e1 = new HashMap<>(env);
                e1.put(cA.get(i), 1.0);
                Map<String, Double> e2 = new HashMap<>(env);
                e2.put(cA.get(i), 2.0);
                Double v1 = safeEval(a, e1);
                Double v2 = safeEval(a, e2);
                if (v1 == null || v2 == null) return false;
                double coeff = v1 - base0A[p];
                if (!close(v2 - base0A[p], 2.0 * coeff)) return null; // 非线性
                baseA.get(i)[p] = coeff;
            }
            for (int i = 0; i < cB.size(); i++) {
                Map<String, Double> e1 = new HashMap<>(env);
                e1.put(cB.get(i), 1.0);
                Map<String, Double> e2 = new HashMap<>(env);
                e2.put(cB.get(i), 2.0);
                Double v1 = safeEval(b, e1);
                Double v2 = safeEval(b, e2);
                if (v1 == null || v2 == null) return false;
                double coeff = v1 - base0B[p];
                if (!close(v2 - base0B[p], 2.0 * coeff)) return null;
                baseB.get(i)[p] = coeff;
            }
        }
        return canMatchPermutation(baseA, baseB, 0, new boolean[cA.size()]);
    }

    private static boolean canMatchPermutation(List<double[]> aList, List<double[]> bList, int idx, boolean[] used) {
        if (idx == aList.size()) return true;
        double[] va = aList.get(idx);
        for (int j = 0; j < bList.size(); j++) {
            if (used[j]) continue;
            double[] vb = bList.get(j);
            boolean ok = true;
            for (int k = 0; k < va.length; k++) {
                if (!close(va[k], vb[k])) { ok = false; break; }
            }
            if (ok) {
                used[j] = true;
                if (canMatchPermutation(aList, bList, idx + 1, used)) return true;
                used[j] = false;
            }
        }
        return false;
    }

    private static List<Map<String, Double>> generateSamples(Set<String> vars, Random rnd, int maxCount) {
        List<Map<String, Double>> out = new ArrayList<>();
        for (int i = 0; i < maxCount; i++) {
            Map<String, Double> env = new HashMap<>();
            boolean positivePool = i < maxCount / 2;
            for (String v : vars) {
                double val;
                if (v.equals("n")) {
                    val = 2.6 + rnd.nextDouble() * 5.8; // 避开阶乘极点
                } else if (positivePool) {
                    val = 0.85 + rnd.nextDouble() * 3.9;
                } else {
                    val = -3.6 + rnd.nextDouble() * 7.4;
                }
                env.put(v, val);
            }
            out.add(env);
        }
        return out;
    }

    private static Double safeEval(Expr e, Map<String, Double> env) {
        try {
            double v = e.eval(env);
            return Double.isFinite(v) ? v : null;
        } catch (Exception ex) {
            return null;
        }
    }

    private static boolean close(double a, double b) {
        if (!Double.isFinite(a) || !Double.isFinite(b)) return false;
        return Math.abs(a - b) <= TOL_REL * Math.max(1.0, Math.max(Math.abs(a), Math.abs(b)));
    }

    // ---------------- AST 节点 ----------------

    private interface Expr {
        public double eval(Map<String, Double> env);
        public void collectVars(Set<String> out);
        default Set<String> vars() {
            Set<String> s = new TreeSet<>();
            collectVars(s);
            return s;
        }
    }

    private record Num(double v) implements Expr {
        public double eval(Map<String, Double> env) { return v; }
        public void collectVars(Set<String> out) {}
    }

    private record Var(String name) implements Expr {
        public double eval(Map<String, Double> env) { return env.getOrDefault(name, Double.NaN); }
        public void collectVars(Set<String> out) { out.add(name); }
    }

    private record Neg(Expr a) implements Expr {
        public double eval(Map<String, Double> env) { return -a.eval(env); }
        public void collectVars(Set<String> out) { a.collectVars(out); }
    }

    private record Bin(String op, Expr a, Expr b) implements Expr {
        public double eval(Map<String, Double> env) {
            double x = a.eval(env);
            double y = b.eval(env);
            return switch (op) {
                case "+" -> x + y;
                case "-" -> x - y;
                case "*" -> x * y;
                case "/" -> x / y;
                case "^" -> Math.pow(x, y);
                default -> Double.NaN;
            };
        }
        public void collectVars(Set<String> out) { a.collectVars(out); b.collectVars(out); }
    }

    private record Func(String name, Expr arg) implements Expr {
        public double eval(Map<String, Double> env) {
            double x = arg.eval(env);
            return switch (name) {
                case "sin" -> Math.sin(x);
                case "cos" -> Math.cos(x);
                case "tan" -> Math.tan(x);
                case "cot" -> 1.0 / Math.tan(x);
                case "sec" -> 1.0 / Math.cos(x);
                case "csc" -> 1.0 / Math.sin(x);
                case "ln" -> x <= 0 ? Double.NaN : Math.log(x);
                case "log" -> x <= 0 ? Double.NaN : Math.log10(x);
                case "exp" -> Math.exp(x);
                case "arcsin" -> Math.asin(x);
                case "arccos" -> Math.acos(x);
                case "arctan" -> Math.atan(x);
                default -> Double.NaN;
            };
        }
        public void collectVars(Set<String> out) { arg.collectVars(out); }
    }

    private record Fact(Expr a) implements Expr {
        public double eval(Map<String, Double> env) { return gamma(a.eval(env) + 1.0); }
        public void collectVars(Set<String> out) { a.collectVars(out); }
    }

    /** Lanczos 近似 Gamma 函数，支持非整数阶乘且精度 ~1e-14。 */
    private static double gamma(double z) {
        if (!Double.isFinite(z) || z < 0.5 && Math.abs(z - Math.floor(z)) < 1e-12) return Double.NaN;
        double[] p = {676.5203681218851, -1259.1392167224028, 771.32342877765313,
                -176.61502916214059, 12.507343278686905, -0.13857109526572012,
                9.9843695780195716e-6, 1.5056327351493116e-7};
        if (z < 0.5) {
            double s = Math.sin(Math.PI * z);
            if (s == 0) return Double.NaN;
            return Math.PI / (s * gamma(1.0 - z));
        }
        z -= 1.0;
        double x = 0.99999999999980993;
        for (int i = 0; i < p.length; i++) x += p[i] / (z + i + 1.0);
        double t = z + p.length - 0.5;
        return Math.sqrt(2 * Math.PI) * Math.pow(t, z + 0.5) * Math.exp(-t) * x;
    }

    // ---------------- LaTeX 分词与递归下降解析 ----------------

    private record Tok(String type, String text) {}

    private static List<Tok> tokenize(String s) {
        List<Tok> list = new ArrayList<>();
        int i = 0, n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (c == '\\') {
                int j = i + 1;
                while (j < n && Character.isLetter(s.charAt(j))) j++;
                if (j == i + 1) throw new IllegalArgumentException("孤立反斜杠");
                list.add(new Tok("CMD", s.substring(i + 1, j)));
                i = j;
                continue;
            }
            if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(s.charAt(i + 1)))) {
                int j = i;
                boolean dot = false;
                while (j < n && (Character.isDigit(s.charAt(j)) || (s.charAt(j) == '.' && !dot))) {
                    if (s.charAt(j) == '.') dot = true;
                    j++;
                }
                list.add(new Tok("NUM", s.substring(i, j)));
                i = j;
                continue;
            }
            if (Character.isLetter(c)) {
                String matchedFn = null;
                for (String fn : BARE_FUNC_NAMES) {
                    if (s.startsWith(fn, i)) {
                        // 避免把 sinx 识别成 sin + x？sinx 正是 sin(x)！直接匹配函数名即可
                        matchedFn = fn;
                        break;
                    }
                }
                if (matchedFn != null) {
                    list.add(new Tok("CMD", matchedFn));
                    i += matchedFn.length();
                    continue;
                }
                String name = String.valueOf(c);
                int after = i + 1;
                while (after < n && Character.isWhitespace(s.charAt(after))) after++;
                if (after < n && s.charAt(after) == '_') {
                    after++;
                    while (after < n && Character.isWhitespace(s.charAt(after))) after++;
                    if (after < n && s.charAt(after) == '{') {
                        int end = s.indexOf('}', after + 1);
                        if (end < 0) throw new IllegalArgumentException("下标花括号未闭合");
                        name += "_" + s.substring(after + 1, end).replaceAll("\\s+", "");
                        after = end + 1;
                    } else if (after < n) {
                        name += "_" + s.charAt(after);
                        after++;
                    }
                }
                list.add(new Tok("VAR", name));
                i = after;
                continue;
            }
            if ("+-*/^!(){}[],<>".indexOf(c) >= 0) {
                list.add(new Tok("OP", String.valueOf(c)));
                i++;
                continue;
            }
            throw new IllegalArgumentException("无法识别的字符: " + c);
        }
        return list;
    }

    private static final class Parser {
        final List<Tok> toks;
        int pos;

        Parser(List<Tok> toks) { this.toks = toks; }

        boolean isOp(String... ops) {
            if (pos >= toks.size()) return false;
            Tok t = toks.get(pos);
            if (!"OP".equals(t.type())) return false;
            for (String o : ops) if (t.text().equals(o)) return true;
            return false;
        }

        Expr parseExpr() { return parseAddSub(); }

        Expr parseAddSub() {
            Expr left = parseMulDiv();
            while (isOp("+", "-")) {
                String op = toks.get(pos++).text();
                Expr right = parseMulDiv();
                left = new Bin(op, left, right);
            }
            return left;
        }

        Expr parseMulDiv() {
            Expr left = parseUnary();
            while (pos < toks.size()) {
                if (isOp("*", "/")) {
                    String op = toks.get(pos++).text();
                    Expr right = parseUnary();
                    left = new Bin(op, left, right);
                } else if (startsFactor()) {
                    Expr right = parseUnary();
                    left = new Bin("*", left, right);
                } else {
                    break;
                }
            }
            return left;
        }

        private boolean startsFactor() {
            if (pos >= toks.size()) return false;
            Tok t = toks.get(pos);
            if ("NUM".equals(t.type()) || "VAR".equals(t.type()) || "CMD".equals(t.type())) return true;
            return "OP".equals(t.type()) && ("(".equals(t.text()) || "{".equals(t.text()));
        }

        Expr parseUnary() {
            if (isOp("+")) { pos++; return parseUnary(); }
            if (isOp("-")) { pos++; return new Neg(parseUnary()); }
            return parsePower();
        }

        Expr parsePower() {
            Expr base = parsePrimary();
            while (true) {
                if (isOp("^")) {
                    pos++;
                    Expr exp = isOp("{") ? parsePrimary() : parseUnary();
                    base = new Bin("^", base, exp);
                } else if (isOp("!")) {
                    pos++;
                    base = new Fact(base);
                } else {
                    break;
                }
            }
            return base;
        }

        Expr parseFuncArg() {
            // 函数实参：一元号 + power（不含后续加减），如 \ln\cos1 -> ln(cos(1))，\ln 2 + 3 -> ln(2)+3
            return parseUnary();
        }

        Expr parsePrimary() {
            if (pos >= toks.size()) throw new IllegalArgumentException("意外结束");
            Tok t = toks.get(pos);
            if ("NUM".equals(t.type())) {
                pos++;
                return new Num(Double.parseDouble(t.text()));
            }
            if ("VAR".equals(t.type())) {
                pos++;
                return "e".equals(t.text()) ? new Num(Math.E) : new Var(t.text());
            }
            if ("OP".equals(t.type()) && ("(".equals(t.text()) || "{".equals(t.text()) || "[".equals(t.text()))) {
                String close = "(".equals(t.text()) ? ")" : ("{".equals(t.text()) ? "}" : "]");
                pos++;
                Expr inner = parseExpr();
                if (!isOp(close)) throw new IllegalArgumentException("括号未闭合");
                pos++;
                return inner;
            }
            if ("CMD".equals(t.type())) {
                String cmd = t.text();
                pos++;
                switch (cmd) {
                    case "frac" -> {
                        Expr num = parseFracArg();
                        Expr den = parseFracArg();
                        return new Bin("/", num, den);
                    }
                    case "sqrt" -> {
                        Expr index = null;
                        if (isOp("[")) {
                            pos++;
                            index = parseExpr();
                            if (!isOp("]")) throw new IllegalArgumentException("sqrt 下标未闭合");
                            pos++;
                        }
                        Expr rad = parseFracArg();
                        if (index != null) return new Bin("^", rad, new Bin("/", new Num(1), index));
                        return new Bin("^", rad, new Num(0.5));
                    }
                    case "pi" -> { return new Num(Math.PI); }
                    case "infty" -> { return new Num(Double.POSITIVE_INFINITY); }
                    default -> {
                        if (FUNCTIONS.contains(cmd)) {
                            Expr fnPow = null;
                            if (isOp("^")) {
                                pos++;
                                fnPow = isOp("{") ? parsePrimary() : parseUnary();
                            }
                            Expr arg = parseFuncArg();
                            Expr f = new Func(cmd, arg);
                            return fnPow == null ? f : new Bin("^", f, fnPow);
                        }
                        throw new IllegalArgumentException("未知命令 \\" + cmd);
                    }
                }
            }
            throw new IllegalArgumentException("意外 token " + t.text());
        }

        Expr parseFracArg() {
            if (isOp("{")) return parsePrimary();
            // TeX 规则：无花括号参数只取单个 token（\frac12 分子取 1，把剩余的 2 推回 token 流作分母）
            if (pos < toks.size() && "NUM".equals(toks.get(pos).type())) {
                String numText = toks.get(pos).text();
                if (numText.length() > 1) {
                    toks.set(pos, new Tok("NUM", numText.substring(1)));
                    return new Num(Double.parseDouble(numText.substring(0, 1)));
                }
            }
            return parsePrimaryNoImplicit();
        }

        Expr parsePrimaryNoImplicit() {
            // 单命令原子（如 \sqrt2）仍需消费 sqrt 的参数；普通数字/变量只取单个 token
            if (pos < toks.size() && "CMD".equals(toks.get(pos).type())
                    && ("sqrt".equals(toks.get(pos).text()) || FUNCTIONS.contains(toks.get(pos).text()))) {
                return parsePrimary();
            }
            return parsePrimary();
        }
    }
}
