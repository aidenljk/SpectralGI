package dev.spectralgi.api;

import dev.spectralgi.api.GraphicsProgram.Op;
import dev.spectralgi.api.GraphicsProgram.Stage;
import dev.spectralgi.api.GraphicsProgram.Word;

import java.util.ArrayList;
import java.util.List;

import static dev.spectralgi.api.GraphicsProgram.MAX_INSTRUCTIONS;
import static dev.spectralgi.api.GraphicsProgram.MAX_TEMPORARIES;

/** Fallback for a stage that exceeds the device stack in source order.
 * All operands are pure. Reorder their evaluation without reassociating
 * arithmetic, folding expressions or changing the bytecode format. */
final class ExpressionOrder {
    private static final int[][] ORIGINAL = {{0, 1, 2}};
    private static final int[][] BINARY = {{0, 1}, {1, 0}};
    private static final int[][] VECTOR = {
            {0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}
    };

    // Substitute the preceding stage only at explicit value reads.
    // A table remains attached to its instruction. Image taps still
    // read the immutable input, never an unfinished adjacent pixel.
    static List<Word> chain(Stage stage, List<Word> first, List<Word> next) {
        if (first == null || next.stream().noneMatch(w -> w.op() == Op.VALUE)) return next;
        var result = new ArrayList<Word>();
        int stack = 0, peak = 0;
        for (var word : next) {
            if (word.op() == Op.VALUE) result.addAll(first);
            else result.add(word);
            if (result.size() > MAX_INSTRUCTIONS)
                throw new IllegalArgumentException("Combined " + stage.id() + " exceeds " + MAX_INSTRUCTIONS + " instructions");
        }
        for (var word : result) {
            stack += 1 - word.op().operands();
            peak = Math.max(peak, stack);
        }
        if (peak <= MAX_TEMPORARIES) return List.copyOf(result);
        var fitted = fit(result);
        if (fitted == null)
            throw new IllegalArgumentException("Combined " + stage.id() + " cannot fit the expression stack");
        return fitted;
    }

    private static int[][] orders(Op op) {
        return switch (op) {
            case ADD, MUL, MIN, MAX, DOT -> BINARY;
            case VEC3 -> VECTOR;
            default -> ORIGINAL;
        };
    }

    // For each subtree, keep the shortest program for every available stack
    // size. A reversed sum is free. A reordered vector needs one swizzle,
    // so a locally shallower tree is not always the cheapest legal one.
    private record Plan(List<Word> code) {}

    static List<Word> fit(List<Word> input) {
        var roots = new ArrayList<Plan[]>();
        for (Word word : input) {
            int n = word.op().operands();
            int start = roots.size() - n;
            Plan[] plans = new Plan[MAX_TEMPORARIES + 1];
            for (int room = Math.max(n, 1); room <= MAX_TEMPORARIES; room++) {
                choice: for (int[] order : orders(word.op())) {
                    boolean swizzle = word.op() == Op.VEC3 && order != VECTOR[0];
                    int cost = swizzle ? 2 : 1;
                    for (int i = 0; i < n; i++) {
                        Plan arg = roots.get(start + order[i])[room - i];
                        if (arg == null) continue choice;
                        cost += arg.code.size();
                    }
                    if (cost > MAX_INSTRUCTIONS || plans[room] != null && cost >= plans[room].code.size()) continue;
                    var code = new ArrayList<Word>(cost);
                    for (int i = 0; i < n; i++) code.addAll(roots.get(start + order[i])[room - i].code);
                    code.add(word);
                    if (swizzle) {
                        int[] index = new int[3];
                        for (int i = 0; i < 3; i++) index[order[i]] = i;
                        code.add(new Word(Op.SWIZZLE, index[0], index[1], index[2]));
                    }
                    plans[room] = new Plan(code);
                }
            }
            roots.subList(start, roots.size()).clear();
            roots.add(plans);
        }
        Plan root = roots.getFirst()[MAX_TEMPORARIES];
        return root == null ? null : List.copyOf(root.code);
    }
}
