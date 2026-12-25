package com.kaoyan.studio.modules.study;

import com.vladsch.flexmark.html.HtmlRenderer;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.data.MutableDataSet;

public final class MarkdownHtml {
    private static final MutableDataSet OPTIONS = new MutableDataSet();
    private static final Parser PARSER;
    private static final HtmlRenderer RENDERER;

    static {
        OPTIONS.set(HtmlRenderer.SOFT_BREAK, "<br/>\n");
        PARSER = Parser.builder(OPTIONS).build();
        RENDERER = HtmlRenderer.builder(OPTIONS).build();
    }

    private MarkdownHtml() {}

    public static String toHtml(String md) {
        return RENDERER.render(PARSER.parse(md == null ? "" : md));
    }

    /** 报告里题干已可能含安全原卷 HTML/SVG 块，纯 HTML 行保留，纯 Markdown 行转 HTML */
    public static String toHtmlSafe(String md) {
        if (md == null) return "";
        return toHtml(md);
    }
}
