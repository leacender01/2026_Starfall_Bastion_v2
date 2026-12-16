package com.starfall.bastion.util;

/**
 * Pure-Java full-width to half-width text normalizer for Chinese IME resilience.
 */
public final class TextNormalizer {
    private TextNormalizer() {}

    public static char normalizeTypedChar(char codePoint, String currentValue) {
        if (codePoint == '\u3000') return ' ';
        if (codePoint == '\uFF0F') return '/';
        if ((codePoint >= '\uFF10' && codePoint <= '\uFF19')
                || (codePoint >= '\uFF21' && codePoint <= '\uFF3A')
                || (codePoint >= '\uFF41' && codePoint <= '\uFF5A')) {
            return (char) (codePoint - 0xFEE0);
        }
        boolean commandCtx = currentValue != null
                && (currentValue.startsWith("/") || currentValue.startsWith("\uFF0F"));
        if (commandCtx && codePoint >= '\uFF01' && codePoint <= '\uFF5E') {
            return (char) (codePoint - 0xFEE0);
        }
        return codePoint;
    }

    public static String normalizeInsertedText(String text, String currentValue) {
        if (text == null || text.isEmpty()) return text;
        String ctx = currentValue != null ? currentValue : "";
        boolean changed = false;
        StringBuilder sb = null;
        for (int i = 0; i < text.length(); i++) {
            char orig = text.charAt(i);
            String probeCtx = (ctx.isEmpty() && i == 0) ? text : (ctx.isEmpty() ? (sb != null ? sb.toString() : text) : ctx);
            char norm = normalizeTypedChar(orig, probeCtx);
            if (norm != orig) {
                if (sb == null) {
                    sb = new StringBuilder(text.length());
                    sb.append(text, 0, i);
                }
                sb.append(norm);
                changed = true;
            } else if (sb != null) {
                sb.append(orig);
            }
        }
        return changed && sb != null ? sb.toString() : text;
    }
}
