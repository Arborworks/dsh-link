package dev.danielstephenson.arbor.dshlink;

/**
 * Cleaning for text that came from outside this server (another server's chat, dsh-api error text, shared
 * warp data). Control characters, the section sign (Minecraft's formatting prefix), and invisible
 * format characters (bidi overrides, zero-width marks) are dropped, and the length is capped by code
 * points, so a message can neither restyle the chat, hide its sender, nor split a surrogate pair.
 */
final class Untrusted {
    private Untrusted() {}

    static String clean(String s, int maxCodePoints) {
        if (s == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(Math.min(s.length(), maxCodePoints * 2));
        int count = 0;
        for (int i = 0; i < s.length() && count < maxCodePoints; ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '§') {
                continue;
            }
            int type = Character.getType(cp);
            if (type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE
                    || type == Character.UNASSIGNED || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR || type == Character.PRIVATE_USE) {
                if (cp == '\n' || cp == '\t' || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) {
                    b.append(' ');
                    count++;
                }
                continue;
            }
            b.appendCodePoint(cp);
            count++;
        }
        return b.toString().strip();
    }

    /** Own players' text going out: only the length cap, by code points (never splits a surrogate pair). */
    static String cut(String s, int maxCodePoints) {
        if (s == null) {
            return "";
        }
        return s.codePointCount(0, s.length()) <= maxCodePoints ? s : s.substring(0, s.offsetByCodePoints(0, maxCodePoints));
    }

    /** A dimension id such as {@code minecraft:the_nether}. */
    static boolean validDimension(String d) {
        return d != null && d.length() <= 128 && d.matches("[a-z0-9_.-]+:[a-z0-9_./-]+");
    }

    /** Coordinates a vanilla world can hold: finite, within the world border limit, y within build range. */
    static boolean validCoordinates(double x, double y, double z) {
        return Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z)
                && Math.abs(x) <= 29_999_000 && Math.abs(z) <= 29_999_000 && y >= -2048 && y <= 4096;
    }
}
