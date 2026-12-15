package io.testforge.console;

import java.util.ArrayList;
import java.util.List;

/**
 * A unified diff of two texts, as {@code git diff} prints it, with three
 * lines of context — what the page shows before a decision is written.
 * The common head and tail are trimmed first; the middle is compared line by
 * line while it is small enough, and shown as removed then added otherwise.
 */
final class TextDiff {

    static final int CONTEXT = 3;
    static final int MAX_MIDDLE = 4000;

    private TextDiff() {
    }

    private record Op(char kind, String line, int a, int b) {
    }

    static String unified(String name, String before, String after) {
        List<String> a = lines(before);
        List<String> b = lines(after);
        int head = 0;
        while (head < a.size() && head < b.size() && a.get(head).equals(b.get(head))) {
            head++;
        }
        int tail = 0;
        while (tail < a.size() - head && tail < b.size() - head
                && a.get(a.size() - 1 - tail).equals(b.get(b.size() - 1 - tail))) {
            tail++;
        }
        List<Op> ops = new ArrayList<>();
        for (int i = 0; i < head; i++) {
            ops.add(new Op(' ', a.get(i), i, i));
        }
        middle(a.subList(head, a.size() - tail), b.subList(head, b.size() - tail), head, head, ops);
        for (int i = 0; i < tail; i++) {
            int ai = a.size() - tail + i;
            int bi = b.size() - tail + i;
            ops.add(new Op(' ', a.get(ai), ai, bi));
        }
        if (ops.stream().allMatch(op -> op.kind() == ' ')) {
            return "";
        }
        StringBuilder out = new StringBuilder("--- a/" + name + "\n+++ b/" + name + "\n");
        int i = 0;
        while (i < ops.size()) {
            if (ops.get(i).kind() == ' ') {
                i++;
                continue;
            }
            int start = Math.max(0, i - CONTEXT);
            int end = i;
            int quiet = 0;
            while (end < ops.size() && quiet <= 2 * CONTEXT) {
                quiet = ops.get(end).kind() == ' ' ? quiet + 1 : 0;
                end++;
            }
            end = Math.min(ops.size(), end - Math.max(0, quiet - CONTEXT));
            List<Op> hunk = ops.subList(start, end);
            int aStart = hunk.stream().filter(op -> op.kind() != '+').mapToInt(Op::a).findFirst().orElse(start);
            int bStart = hunk.stream().filter(op -> op.kind() != '-').mapToInt(Op::b).findFirst().orElse(start);
            long aCount = hunk.stream().filter(op -> op.kind() != '+').count();
            long bCount = hunk.stream().filter(op -> op.kind() != '-').count();
            out.append("@@ -").append(aCount == 0 ? aStart : aStart + 1).append(',').append(aCount)
                    .append(" +").append(bCount == 0 ? bStart : bStart + 1).append(',').append(bCount).append(" @@\n");
            hunk.forEach(op -> out.append(op.kind()).append(op.line()).append('\n'));
            i = end;
        }
        return out.toString();
    }

    private static void middle(List<String> a, List<String> b, int aOffset, int bOffset, List<Op> ops) {
        if ((long) a.size() * b.size() > (long) MAX_MIDDLE * MAX_MIDDLE / 4 || a.isEmpty() || b.isEmpty()) {
            for (int i = 0; i < a.size(); i++) {
                ops.add(new Op('-', a.get(i), aOffset + i, bOffset));
            }
            for (int j = 0; j < b.size(); j++) {
                ops.add(new Op('+', b.get(j), aOffset + a.size(), bOffset + j));
            }
            return;
        }
        int[][] lcs = new int[a.size() + 1][b.size() + 1];
        for (int i = a.size() - 1; i >= 0; i--) {
            for (int j = b.size() - 1; j >= 0; j--) {
                lcs[i][j] = a.get(i).equals(b.get(j)) ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }
        int i = 0;
        int j = 0;
        while (i < a.size() || j < b.size()) {
            if (i < a.size() && j < b.size() && a.get(i).equals(b.get(j))) {
                ops.add(new Op(' ', a.get(i), aOffset + i, bOffset + j));
                i++;
                j++;
            } else if (j < b.size() && (i == a.size() || lcs[i][j + 1] >= lcs[i + 1][j])) {
                ops.add(new Op('+', b.get(j), aOffset + i, bOffset + j));
                j++;
            } else {
                ops.add(new Op('-', a.get(i), aOffset + i, bOffset + j));
                i++;
            }
        }
    }

    private static List<String> lines(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>(List.of(text.split("\n", -1)));
        if (lines.getLast().isEmpty()) {
            lines.removeLast();
        }
        return lines;
    }
}
