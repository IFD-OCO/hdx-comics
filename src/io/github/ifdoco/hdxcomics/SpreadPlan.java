package io.github.ifdoco.hdxcomics;

/** Immutable, zero-based reading order. RTL affects placement, not page membership. */
final class SpreadPlan {
    private final int[] anchors;

    static boolean enabled(int width, int height) {
        return width >= 2400 && height > 0 && width > height;
    }

    // single[i] marks a wide or unidentified image. Missing flags are also single.
    // Restart the chosen phase after each such image, not just after the cover.
    SpreadPlan(int count, boolean enabled, boolean shifted, boolean[] single) {
        anchors = new int[count];
        int pairStart = 1;
        for (int i = 0; i < count; i++) {
            anchors[i] = i;
            if (!enabled || i == 0 || single == null || i >= single.length || single[i]) {
                pairStart = i + (shifted ? 2 : 1);
            } else if (i == pairStart + 1) {
                // Only join the pages once both have proved eligible.
                anchors[i] = pairStart;
                pairStart += 2;
            }
        }
    }

    // Map the original focus on each rotation/phase change. Bookmark this result.
    int anchor(int page) {
        return page >= 0 && page < anchors.length ? anchors[page] : -1;
    }

    int second(int page) {
        int first = anchor(page);
        return first >= 0 && anchor(first + 1) == first ? first + 1 : -1;
    }

    // Navigation from either member of a spread; -1 means no such neighbor.
    int next(int page) {
        int first = anchor(page);
        if (first < 0) return -1;
        return anchor(first + (second(first) < 0 ? 1 : 2));
    }

    int previous(int page) {
        return anchor(anchor(page) - 1);
    }

    int turn(int page, int delta) {
        if (delta > 0) return next(page);
        if (delta < 0) return previous(page);
        return anchor(page);
    }

    String progress(int page) {
        int first = anchor(page);
        if (first < 0) return "";
        int other = second(first);
        int end = (other < 0 ? first : other) + 1;
        String range = other < 0 ? String.valueOf(end) : (first + 1) + "–" + end;
        long percent = 100L * end / anchors.length;
        return range + "/" + anchors.length + " | " + (percent == 0 ? "<1%" : percent + "%");
    }
}
