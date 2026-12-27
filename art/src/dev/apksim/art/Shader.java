package dev.apksim.art;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Software RuntimeShader for the arithmetic subset of AGSL. Compile expressions into a bounded
 * sequence of vector operations. Inline guest functions and constant-trip loops, never submit guest
 * source to a host compiler. Each register holds one channel of a small batch of adjacent pixels.
 */
final class Shader {
  static final String TYPE = "Landroid/graphics/RuntimeShader;";
  private static final int BATCH = 128;
  private final float[] x = new float[BATCH], y = new float[BATCH];
  private final Map<String, float[][]> uniforms = new HashMap<>();
  private final List<Op> operations = new ArrayList<>();
  private final float[][] rgba;

  private record Op(char code, float[] a, float[] b, float[] out) {
    void run(int n) {
      switch (code) {
        case '+' -> { for (int i = 0; i < n; i++) out[i] = a[i] + b[i]; }
        case '-' -> { for (int i = 0; i < n; i++) out[i] = a[i] - b[i]; }
        case '*' -> { for (int i = 0; i < n; i++) out[i] = a[i] * b[i]; }
        case '/' -> { for (int i = 0; i < n; i++) out[i] = a[i] / b[i]; }
        case '<' -> { for (int i = 0; i < n; i++) out[i] = Math.min(a[i], b[i]); }
        case '>' -> { for (int i = 0; i < n; i++) out[i] = Math.max(a[i], b[i]); }
        case 'f' -> { for (int i = 0; i < n; i++) out[i] = (float) Math.floor(a[i]); }
        case 's' -> { for (int i = 0; i < n; i++) out[i] = (float) Math.sin(a[i]); }
        case 'c' -> { for (int i = 0; i < n; i++) out[i] = (float) Math.cos(a[i]); }
        case 'a' -> { for (int i = 0; i < n; i++) out[i] = Math.abs(a[i]); }
        case 'q' -> { for (int i = 0; i < n; i++) out[i] = (float) Math.sqrt(a[i]); }
        default -> throw new AssertionError(code);
      }
    }
  }

  Shader(String source) { rgba = new Parser(source).program(); }

  static Object invoke(Vm.Obj self, String method, Object[] args) {
    if (method.equals("<init>(Ljava/lang/String;)V")) {
      self.data = new Shader((String) args[0]);
    } else if (method.startsWith("setFloatUniform(Ljava/lang/String;")) {
      float[] value;
      if (args[1] instanceof float[] array) value = array;
      else {
        value = new float[args.length - 1];
        for (int i = 0; i < value.length; i++) value[i] = Float.intBitsToFloat((int) args[i+1]);
      }
      ((Shader) self.data).uniform((String) args[0], value);
    } else throw new UnsupportedOperationException(TYPE + "." + method);
    return null;
  }

  synchronized void uniform(String name, float... values) {
    float[][] dest = uniforms.get(name);
    if (dest == null || dest.length != values.length) throw new Vm.Thrown(new IllegalArgumentException("Uniform " + name));
    for (int i = 0; i < dest.length; i++) Arrays.fill(dest[i], values[i]);
  }

  private static int byteValue(float f) { return Math.min(255, Math.max(0, Math.round(f * 255))); }

  synchronized void paint(Graphics2D g, int left, int top, int width, int height) {
    // No second frame retained for the shader. AGSL output colors are premultiplied.
    BufferedImage line = new BufferedImage(width, 1, BufferedImage.TYPE_INT_ARGB_PRE);
    int[] pixels = ((DataBufferInt) line.getRaster().getDataBuffer()).getData();
    try {
      for (int row = 0; row < height; row++) {
        Arrays.fill(y, row + .5f);
        for (int col = 0; col < width; col += BATCH) {
          int n = Math.min(BATCH, width - col);
          for (int i = 0; i < n; i++) x[i] = col + i + .5f;
          for (int i = 0; i < operations.size(); i++) operations.get(i).run(n);
          for (int i = 0; i < n; i++) {
            pixels[col+i] = byteValue(rgba[3][i]) << 24 | byteValue(rgba[0][i]) << 16
                | byteValue(rgba[1][i]) << 8 | byteValue(rgba[2][i]);
          }
        }
        g.drawImage(line, left, top + row, null);
      }
    } finally { line.flush(); }
  }

  private record Function(List<String> args, int body, int width) {}
  private record Expression(char code, float[] a, float[] b) {}
  private static final Pattern TOKEN = Pattern.compile(
      "//[^\\n]*|/\\*.*?\\*/|[a-zA-Z_][a-zA-Z_0-9]*|(?:[0-9]+\\.?[0-9]*|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?"
      + "|\\+\\+|[-+*/]=|\\S", Pattern.DOTALL);

  private final class Parser {
    final List<String> tokens = new ArrayList<>();
    final Map<String, Function> functions = new HashMap<>();
    final Map<Float, float[]> literals = new HashMap<>();
    final Map<Expression, float[]> registers = new HashMap<>();
    Map<String, float[][]> locals;
    int position, depth, steps;

    Parser(String source) {
      if (source.length() > 32768) throw unsupported("source size");
      Matcher matcher = TOKEN.matcher(source);
      while (matcher.find()) {
        String s = matcher.group();
        if (!s.startsWith("//") && !s.startsWith("/*")) tokens.add(s);
      }
    }

    private UnsupportedOperationException unsupported(String what) {
      return new UnsupportedOperationException("AGSL " + what + " at token " + position);
    }

    String peek() { return position < tokens.size() ? tokens.get(position) : ""; }
    String next() {
      if (++steps > 65_536 || position >= tokens.size()) throw unsupported("unexpected end or instruction limit");
      return tokens.get(position++);
    }
    boolean take(String token) {
      if (!peek().equals(token)) return false;
      next();
      return true;
    }
    void expect(String token) {
      if (!take(token)) throw unsupported("expected " + token + ", got " + peek());
    }

    int width(String type) {
      return switch (type) {
        case "half", "float" -> 1;
        case "half2", "float2" -> 2;
        case "half3", "float3" -> 3;
        case "half4", "float4" -> 4;
        default -> 0;
      };
    }

    int type() {
      int components = width(next());
      if (components == 0) throw unsupported("type");
      return components;
    }

    int block() {
      expect("{");
      int body = position;
      int nesting = 1;
      while (nesting > 0) {
        String s = next();
        if (s.equals("{")) nesting++;
        if (s.equals("}")) nesting--;
      }
      return body;
    }

    float[][] program() {
      while (!peek().isEmpty()) {
        if (take("uniform")) {
          int size = type();
          String name = next();
          if (uniforms.size() >= 64 || uniforms.put(name, new float[size][BATCH]) != null)
            throw unsupported("uniform count or duplicate name");
          expect(";");
        } else {
          int size = type();
          String name = next();
          expect("(");
          List<String> parameters = new ArrayList<>();
          if (!take(")")) {
            do {
              type();
              parameters.add(next());
            } while (take(","));
            expect(")");
          }
          functions.put(name, new Function(parameters, block(), size));
        }
      }
      float[][] output = function("main", Collections.singletonList(new float[][]{x, y}));
      if (output.length != 4) throw unsupported("main return type");
      return output;
    }

    float[][] function(String name, List<float[][]> args) {
      Function fn = functions.get(name);
      if (fn == null || fn.args.size() != args.size()) throw unsupported("function " + name);
      int saved = position;
      Map<String, float[][]> parent = locals;
      locals = new HashMap<>();
      for (int i = 0; i < args.size(); i++) locals.put(fn.args.get(i), args.get(i));
      position = fn.body;
      while (!take("return")) statement();
      float[][] result = expression(0);
      expect(";");
      expect("}");
      if (result.length != fn.width) throw unsupported("return type of " + name);
      position = saved;
      locals = parent;
      return result;
    }

    void statement() {
      if (take("for")) {
        expect("(");
        expect("int");
        String index = next();
        expect("=");
        int from = integer();
        expect(";");
        expect(index);
        expect("<");
        int end = integer();
        expect(";");
        expect(index);
        expect("++");
        expect(")");
        if (end - from > 32 || ++depth > 64) throw unsupported("loop limit");
        int body = block(), after = position;
        for (int i = from; i < end; i++) {
          locals.put(index, scalar(i));
          position = body;
          while (!take("}")) statement();
        }
        locals.remove(index);
        position = after;
        depth--;
        return;
      }
      int size = width(peek());
      if (size > 0) next();
      String name = next();
      float[][] old = locals.get(name);
      if (size == 0 && old == null) throw unsupported("variable " + name);
      String op = next();
      float[][] value = expression(0);
      expect(";");
      if (!op.equals("=")) {
        if (old == null || op.length() != 2 || !op.endsWith("=")) throw unsupported("assignment " + op);
        value = binary(op.charAt(0), old, value);
      }
      if (value.length != (size == 0 ? old.length : size)) throw unsupported("assignment width");
      locals.put(name, value);
    }

    int integer() {
      try { return Integer.parseInt(next()); }
      catch (NumberFormatException ex) { throw unsupported("integer loop bounds"); }
    }

    float[][] expression(int precedence) {
      if (++depth > 64) throw unsupported("expression depth");
      String token = next();
      float[][] value;
      if (token.equals("(")) {
        value = expression(0);
        expect(")");
      } else if (token.equals("-")) value = binary('-', scalar(0), expression(3));
      else if (take("(")) {
        List<float[][]> args = new ArrayList<>();
        if (!take(")")) {
          do { args.add(expression(0)); } while (take(","));
          expect(")");
        }
        value = call(token, args);
      } else {
        value = locals.getOrDefault(token, uniforms.get(token));
        if (value == null) {
          try { value = scalar(Float.parseFloat(token)); }
          catch (NumberFormatException ex) { throw unsupported("token " + token); }
        }
      }
      if (take(".")) {
        String channels = next();
        if (channels.length() > 4) throw unsupported("swizzle");
        float[][] result = new float[channels.length()][];
        for (int i = 0; i < result.length; i++) {
          int component = "xyzwrgba".indexOf(channels.charAt(i)) % 4;
          if (component < 0 || component >= value.length) throw unsupported("component");
          result[i] = value[component];
        }
        value = result;
      }
      while (true) {
        int rank = switch (peek()) { case "+", "-" -> 1; case "*", "/" -> 2; default -> 0; };
        if (rank <= precedence) break;
        value = binary(next().charAt(0), value, expression(rank));
      }
      depth--;
      return value;
    }

    float[][] scalar(float n) {
      return new float[][]{literals.computeIfAbsent(n, k -> {
        float[] values = new float[BATCH];
        Arrays.fill(values, k);
        return values;
      })};
    }

    float[] op(char code, float[] a, float[] b) {
      // Identical subexpressions, including repeated function arguments, share a register.
      return registers.computeIfAbsent(new Expression(code, a, b), key -> {
        if (operations.size() >= 4096) throw unsupported("operation limit");
        float[] out = new float[BATCH];
        operations.add(new Op(code, a, b, out));
        return out;
      });
    }

    float[][] binary(char code, float[][] a, float[][] b) {
      if (a.length != b.length && a.length != 1 && b.length != 1) throw unsupported("vector sizes");
      float[][] result = new float[Math.max(a.length, b.length)][];
      for (int i = 0; i < result.length; i++) result[i] = op(code, a[i % a.length], b[i % b.length]);
      return result;
    }

    float[][] call(String name, List<float[][]> args) {
      int size = width(name);
      if (size > 0) {
        float[][] value = new float[size][];
        int i = 0;
        for (float[][] arg : args) for (float[] channel : arg) {
          if (i == size) throw unsupported("constructor " + name);
          value[i++] = channel;
        }
        if (i == 1) Arrays.fill(value, value[0]);
        else if (i != size) throw unsupported("constructor " + name);
        return value;
      }
      if (functions.containsKey(name)) return function(name, args);
      int count = switch (name) { case "mix", "clamp" -> 3; case "dot", "min", "max" -> 2; default -> 1; };
      if (args.size() != count) throw unsupported(name);
      float[][] a = args.get(0), b = count > 1 ? args.get(1) : null;
      switch (name) {
        case "mix": return binary('+', a, binary('*', binary('-', b, a), args.get(2)));
        case "clamp": return binary('<', binary('>', a, b), args.get(2));
        case "min": return binary('<', a, b);
        case "max": return binary('>', a, b);
        case "dot": {
          float[][] terms = binary('*', a, b);
          float[] sum = terms[0];
          for (int i = 1; i < terms.length; i++) sum = op('+', sum, terms[i]);
          return new float[][]{sum};
        }
        default: {
          char code = switch (name) {
            case "floor", "fract" -> 'f';
            case "sin" -> 's';
            case "cos" -> 'c';
            case "abs" -> 'a';
            case "sqrt" -> 'q';
            default -> throw unsupported("function " + name);
          };
          float[][] result = new float[a.length][];
          for (int i = 0; i < a.length; i++) result[i] = op(code, a[i], null);
          return name.equals("fract") ? binary('-', a, result) : result;
        }
      }
    }
  }
}
