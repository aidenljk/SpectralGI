package dev.spectralgi.api;

import dev.spectralgi.api.GraphicsProgram.Op;
import dev.spectralgi.api.GraphicsProgram.Stage;
import dev.spectralgi.api.GraphicsProgram.Word;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static dev.spectralgi.api.GraphicsProgram.*;

/** A direct expression-to-postfix compiler. A let can only refer to previous lets. Bound
 * expansion while emitting words, so very small inputs cannot cause exponential growth. */
final class Expressions {
    private final Map<String, List<Word>> bindings = new HashMap<>();
    private final EnumMap<Stage, List<Word>> code = new EnumMap<>(Stage.class);
    private final ArrayList<Word> words = new ArrayList<>();
    private String line;
    private int row, at, stack, peak;
    private Stage stage;

    static EnumMap<Stage, List<Word>> parse(String source) {
        if (source.length() > MAX_SOURCE) throw new IllegalArgumentException("Pack exceeds 64 Ki characters");
        return new Expressions().read(source);
    }
    private EnumMap<Stage, List<Word>> read(String source) {
        boolean header = false;
        var assigned = EnumSet.noneOf(Stage.class);
        for (String raw : source.split("\\R", -1)) {
            ++row;
            int hash = raw.indexOf('#');
            line = hash < 0 ? raw : raw.substring(0, hash);
            at = !header && line.startsWith("\ufeff") ? 1 : 0;
            if (peek() == 0 && at == line.length()) continue;
            if (!header) {
                if (!line.substring(at).strip().equals("spectralgi " + VERSION))
                    throw error("expected spectralgi " + VERSION);
                header = true;
                continue;
            }
            if (line.startsWith("---", at) && line.substring(at + 3).isBlank()) {
                header = false;
                assigned.clear();
                bindings.clear();
                continue;
            }
            String name = identifier();
            stage = null;
            if (name.equals("let")) {
                name = identifier();
                if (name.equals("pi") || name.equals("let") || operation(name) != null || bindings.containsKey(name))
                    throw error("reserved or duplicate name '" + name + "'");
            } else {
                try { stage = Stage.valueOf(name.toUpperCase(Locale.ROOT)); }
                catch (IllegalArgumentException e) { throw error("unknown stage '" + name + "'"); }
                if (!assigned.add(stage)) throw error("duplicate stage '" + name + "'");
            }
            require('=');
            stack = peak = 0;
            words.clear();
            expression(0, 0);
            if (peek() != 0 || at != line.length() || stack != 1) throw error("unexpected input");
            List<Word> compiled = peak <= MAX_TEMPORARIES ? List.copyOf(words) : ExpressionOrder.fit(words);
            if (compiled == null) throw error("expression cannot fit " + MAX_TEMPORARIES + " temporaries and " + MAX_INSTRUCTIONS + " instructions");
            if (stage == null) bindings.put(name, compiled);
            else {
                try {
                    code.put(stage, ExpressionOrder.chain(stage, code.get(stage), compiled));
                } catch (IllegalArgumentException e) {
                    throw error(e.getMessage());
                }
            }
        }
        if (!header) throw error("missing spectralgi " + VERSION + " header");
        return code;
    }

    private char peek() {
        while (at < line.length() && Character.isWhitespace(line.charAt(at))) ++at;
        return at < line.length() ? line.charAt(at) : 0;
    }
    private boolean accept(char c) {
        if (peek() != c) return false;
        ++at;
        return true;
    }
    private void require(char c) { if (!accept(c)) throw error("expected '" + c + "'"); }
    private static boolean letter(char c) { return c >= 'a' && c <= 'z' || c == '_'; }
    private static boolean digit(char c) { return c >= '0' && c <= '9'; }
    private String identifier() {
        if (!letter(peek())) throw error("expected a lowercase name");
        int start = at++;
        while (at < line.length() && (letter(line.charAt(at)) || digit(line.charAt(at)))) ++at;
        return line.substring(start, at);
    }
    private float number() {
        int start = at;
        while (at < line.length() && digit(line.charAt(at))) ++at;
        if (at < line.length() && line.charAt(at) == '.') {
            ++at;
            while (at < line.length() && digit(line.charAt(at))) ++at;
        }
        if (at < line.length() && (line.charAt(at) == 'e' || line.charAt(at) == 'E')) {
            ++at;
            if (at < line.length() && (line.charAt(at) == '-' || line.charAt(at) == '+')) ++at;
            while (at < line.length() && digit(line.charAt(at))) ++at;
        }
        float f;
        try { f = Float.parseFloat(line.substring(start, at)); }
        catch (NumberFormatException e) { throw error("expected a decimal number"); }
        if (!Float.isFinite(f) || Math.abs(f) > 1e7f) throw error("number out of range");
        return f;
    }
    private float literal() {
        boolean minus = accept('-');
        if (!digit(peek()) && peek() != '.') throw error("expected a numeric literal");
        return minus ? -number() : number();
    }
    // The archive already stores three components in a constant. A
    // literal colour costs one instruction and one temporary, just like
    // a scalar. Do not evaluate floating-point expressions on the host.
    private boolean vectorLiteral() {
        int start = at;
        float[] v = new float[3];
        for (int i = 0; i < 3; i++) {
            boolean minus = accept('-');
            if (!digit(peek()) && peek() != '.') { at = start; return false; }
            v[i] = minus ? -number() : number();
            if (!accept(i == 2 ? ')' : ',')) { at = start; return false; }
        }
        emit(new Word(Op.CONST, v[0], v[1], v[2]));
        return true;
    }
    private void curve(int nesting) {
        require('(');
        expression(0, nesting + 1);
        require(',');
        float start = literal();
        require(',');
        float step = literal();
        if (step < MIN_STEP) throw error("curve spacing must be at least " + MIN_STEP);
        int n = 0;
        float[] data = new float[16];
        while (accept(',')) {
            if (n == MAX_KNOTS) throw error("too many curve samples");
            if (n == data.length) data = Arrays.copyOf(data, n * 2);
            data[n++] = literal();
        }
        require(')');
        if (n < 2) throw error("a curve needs at least two samples");
        emit(new Word(Op.CURVE, start, step, n, Arrays.copyOf(data, n)));
    }

    private void expression(int precedence, int nesting) {
        if (nesting > 32) throw error("expression too deeply nested");
        char c = peek();
        if (accept('(')) { expression(0, nesting + 1); require(')'); }
        else if (accept('-')) { expression(3, nesting + 1); emit(new Word(Op.NEG)); }
        else if (digit(c) || c == '.') {
            float f = number();
            emit(new Word(Op.CONST, f, f, f));
        } else reference(identifier(), nesting);
        while (accept('.')) swizzle(identifier());
        while (true) {
            c = peek();
            int prec = c == '+' || c == '-' ? 1 : c == '*' || c == '/' ? 2 : 0;
            if (prec <= precedence) return;
            ++at;
            expression(prec, nesting + 1);
            emit(new Word(switch (c) { case '+' -> Op.ADD; case '-' -> Op.SUB; case '*' -> Op.MUL; default -> Op.DIV; }));
        }
    }
    private static Op operation(String name) {
        try { return Op.valueOf(name.toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException e) { return null; }
    }
    private void reference(String name, int nesting) {
        if (name.equals("pi")) {
            float pi = (float)Math.PI;
            emit(new Word(Op.CONST, pi, pi, pi));
        } else if (name.equals("curve")) {
            curve(nesting);
        } else if (bindings.containsKey(name)) {
            for (Word word : bindings.get(name)) emit(word);
        } else {
            Op op = operation(name);
            if (op == null || op == Op.CONST || op == Op.SWIZZLE) throw error("unknown name '" + name + "'");
            if (op.operands() > 0) {
                require('(');
                if (op == Op.VEC3 && vectorLiteral()) return;
                for (int i = 0; i < op.operands(); ++i) {
                    if (i != 0) require(',');
                    expression(0, nesting + 1);
                }
                require(')');
            }
            emit(new Word(op));
        }
    }
    private void swizzle(String name) {
        if (name.length() != 1 && name.length() != 3) throw error("use one or three components");
        int[] index = new int[3];
        for (int i = 0; i < 3; ++i) {
            int j = "xyzrgb".indexOf(name.charAt(i % name.length()));
            if (j < 0) throw error("unknown component");
            index[i] = j % 3;
        }
        emit(new Word(Op.SWIZZLE, index[0], index[1], index[2]));
    }
    private void emit(Word word) {
        Op op = word.op();
        if (stage != null && !op.allowed(stage))
            throw error(op.name().toLowerCase(Locale.ROOT) + " is unavailable in " + stage.id());
        if (words.size() == MAX_INSTRUCTIONS) throw error("more than " + MAX_INSTRUCTIONS + " instructions in one expression");
        stack -= op.operands();
        if (stack < 0) throw error("missing operand");
        peak = Math.max(peak, ++stack);
        words.add(word);
    }
    private IllegalArgumentException error(String message) {
        return new IllegalArgumentException("Line " + row + ", column " + (at + 1) + ": " + message);
    }
}
