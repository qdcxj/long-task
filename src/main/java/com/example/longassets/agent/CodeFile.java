package com.example.longassets.agent;

/**
 * 一个抽取出来的代码文件。
 * pathSource 标记路径从哪种策略推断来的，方便排查（INLINE:FILE-COLON / CONTEXT-BEFORE / PACKAGE-CLASS / FALLBACK ...）。
 */
public record CodeFile(
        String relPath,
        String typeName,
        String pkg,
        String lang,
        String content,
        String pathSource
) {}
