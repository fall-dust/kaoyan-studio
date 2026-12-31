package com.kaoyan.studio.modules.kb;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 文档分块：优先按标题层级切段，再按长度合并，目标 300~600 字、重叠 80 字。
 * 表格与代码块整块保留，不跨块切断，避免检索命中时语义残缺。
 */
@Service
public class KbChunkService {

    public record Chunk(int ord, String kind, String heading, String text) {}

    private static final int TARGET = 520;
    private static final int MAX = 900;
    private static final int OVERLAP = 80;

    private record Block(String kind, String heading, String text) {}

    public List<Chunk> split(String markdown) {
        String md = markdown == null ? "" : markdown.replace("\r\n", "\n");
        List<Block> blocks = toBlocks(md);
        // 超长块（大文件里没有空行/标题的连续正文）必须先按句子窗口二次切分，
        // 否则 1.5M 字会被当成 1 个分块，检索命中与引用都不可用。
        List<Block> expanded = new ArrayList<>();
        for (Block b : blocks) {
            String p = b.text() == null ? "" : b.text().trim();
            if (p.isEmpty()) continue;
            if (p.length() <= MAX) {
                expanded.add(b);
                continue;
            }
            for (String w : windowize(p)) expanded.add(new Block(b.kind(), b.heading(), w));
        }
        blocks = expanded;
        List<Chunk> out = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        String bufHeading = "";
        String bufKind = "TEXT";
        String tail = "";

        for (Block b : blocks) {
            String piece = b.text().trim();
            if (piece.isEmpty()) continue;
            if (buf.isEmpty() && !tail.isEmpty()) buf.append(tail).append("\n\n");
            if (buf.isEmpty()) { bufHeading = b.heading(); bufKind = b.kind(); }
            if (buf.length() > 0 && buf.length() + piece.length() > MAX) {
                out.add(new Chunk(out.size(), bufKind.equals("TABLE") ? "TABLE" : bufKind, bufHeading, buf.toString().trim()));
                String flushed = buf.toString();
                tail = flushed.length() > OVERLAP ? flushed.substring(flushed.length() - OVERLAP) : flushed;
                buf.setLength(0);
                bufHeading = b.heading();
                bufKind = b.kind();
            }
            buf.append(piece).append("\n\n");
            if (buf.length() >= TARGET && "TEXT".equals(b.kind())) {
                out.add(new Chunk(out.size(), bufKind, bufHeading, buf.toString().trim()));
                String flushed = buf.toString();
                tail = flushed.length() > OVERLAP ? flushed.substring(flushed.length() - OVERLAP) : flushed;
                buf.setLength(0);
            }
        }
        if (buf.length() > 0) {
            out.add(new Chunk(out.size(), bufKind, bufHeading, buf.toString().trim()));
        }
        // 短块合并：单块不足 40 字且上一块同类，则并入上一块，避免碎片噪音
        List<Chunk> merged = new ArrayList<>();
        for (Chunk c : out) {
            if (c.text().length() < 40 && !merged.isEmpty()
                    && merged.get(merged.size() - 1).text().length() + c.text().length() <= MAX
                    && merged.get(merged.size() - 1).heading().equals(c.heading())) {
                Chunk prev = merged.remove(merged.size() - 1);
                merged.add(new Chunk(prev.ord(), prev.kind(), prev.heading(), prev.text() + "\n\n" + c.text()));
            } else {
                merged.add(new Chunk(merged.size(), c.kind(), c.heading(), c.text()));
            }
        }
        return merged;
    }

    private static final java.util.regex.Pattern SENTENCE =
            java.util.regex.Pattern.compile("(?<=[。！？；!?;\\n])");

    /** 把超长文本按句子聚合成不超过 MAX 的窗口，避免单块过大 */
    private List<String> windowize(String text) {
        List<String> out = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        for (String s : SENTENCE.split(text)) {
            if (s.isEmpty()) continue;
            if (s.length() > MAX) {
                if (buf.length() > 0) {
                    out.add(buf.toString());
                    buf.setLength(0);
                }
                for (int i = 0; i < s.length(); i += TARGET) {
                    out.add(s.substring(i, Math.min(s.length(), i + TARGET)));
                }
                continue;
            }
            if (buf.length() + s.length() > MAX) {
                out.add(buf.toString());
                buf.setLength(0);
            }
            buf.append(s);
            if (buf.length() >= TARGET) {
                out.add(buf.toString());
                buf.setLength(0);
            }
        }
        if (buf.length() > 0) out.add(buf.toString());
        return out;
    }

    private List<Block> toBlocks(String md) {
        List<String> lines = List.of(md.split("\n", -1));
        List<Block> blocks = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        String curKind = "TEXT";
        String heading = "";
        boolean inFence = false;
        StringBuilder table = new StringBuilder();

        for (String raw : lines) {
            String line = raw;
            String t = line.trim();
            if (t.startsWith("```")) {
                if (inFence) {
                    cur.append(line).append('\n');
                    blocks.add(new Block("CODE", heading, cur.toString()));
                    cur.setLength(0);
                    inFence = false;
                } else {
                    flush(blocks, cur, curKind, heading);
                    cur.setLength(0);
                    cur.append(line).append('\n');
                    inFence = true;
                }
                continue;
            }
            if (inFence) { cur.append(line).append('\n'); continue; }
            if (t.startsWith("|")) { table.append(line).append('\n'); continue; }
            if (!table.isEmpty()) { blocks.add(new Block("TABLE", heading, table.toString())); table.setLength(0); }

            if (t.matches("^#{1,6}\\s+.*")) {
                flush(blocks, cur, curKind, heading);
                cur.setLength(0);
                heading = t.replaceAll("^#{1,6}\\s+", "").trim();
                if (heading.length() > 280) heading = heading.substring(0, 280);
                curKind = "TEXT";
                continue;
            }
            if (t.isEmpty()) {
                flush(blocks, cur, curKind, heading);
                cur.setLength(0);
                continue;
            }
            cur.append(line).append('\n');
        }
        if (!table.isEmpty()) blocks.add(new Block("TABLE", heading, table.toString()));
        flush(blocks, cur, curKind, heading);
        return blocks;
    }

    private void flush(List<Block> blocks, StringBuilder cur, String kind, String heading) {
        String text = cur.toString().trim();
        if (!text.isEmpty()) blocks.add(new Block(kind, heading, text));
    }
}
