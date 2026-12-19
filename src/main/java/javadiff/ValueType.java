package javadiff;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** Supported JVM primitive and 1D primitive-array types for symbolic comparison. */
enum ValueType {
    INT("I", "int", 32, 1, Integer.MIN_VALUE, Integer.MAX_VALUE, int.class, null),
    LONG("J", "long", 64, 2, Long.MIN_VALUE, Long.MAX_VALUE, long.class, null),
    BOOLEAN("Z", "boolean", 32, 1, 0, 1, boolean.class, null),
    BYTE("B", "byte", 32, 1, Byte.MIN_VALUE, Byte.MAX_VALUE, byte.class, null),
    SHORT("S", "short", 32, 1, Short.MIN_VALUE, Short.MAX_VALUE, short.class, null),
    CHAR("C", "char", 32, 1, Character.MIN_VALUE, Character.MAX_VALUE, char.class, null),
    INT_ARRAY("[I", "int[]", 32, 1, Integer.MIN_VALUE, Integer.MAX_VALUE, int[].class, INT),
    LONG_ARRAY("[J", "long[]", 64, 1, Long.MIN_VALUE, Long.MAX_VALUE, long[].class, LONG),
    BOOLEAN_ARRAY("[Z", "boolean[]", 8, 1, 0, 1, boolean[].class, BOOLEAN),
    BYTE_ARRAY("[B", "byte[]", 8, 1, Byte.MIN_VALUE, Byte.MAX_VALUE, byte[].class, BYTE),
    SHORT_ARRAY("[S", "short[]", 16, 1, Short.MIN_VALUE, Short.MAX_VALUE, short[].class, SHORT),
    CHAR_ARRAY("[C", "char[]", 16, 1, Character.MIN_VALUE, Character.MAX_VALUE, char[].class, CHAR);

    record Signature(List<ValueType> params, ValueType ret) {
        String descriptor() {
            var sb = new StringBuilder("(");
            for (ValueType p : params) sb.append(p.descriptor);
            sb.append(")").append(ret == null ? "V" : ret.descriptor);
            return sb.toString();
        }

        String paramsDescriptor() {
            var sb = new StringBuilder("(");
            for (ValueType p : params) sb.append(p.descriptor);
            return sb.append(")").toString();
        }

        boolean isVoid() { return ret == null; }

        boolean hasArrayParam() { return params.stream().anyMatch(ValueType::isArray); }

        boolean supportedEntry() { return !isVoid() || hasArrayParam(); }

        boolean allInt() {
            return ret == INT && params.stream().allMatch(t -> t == INT);
        }
    }

    record UserSignature(List<ValueType> params, ValueType ret, boolean matchReturn) {
        boolean matches(Signature actual) {
            if (!actual.params().equals(params)) return false;
            return !matchReturn || actual.ret() == ret;
        }

        String display() {
            var sb = new StringBuilder("(");
            for (ValueType p : params) sb.append(p.descriptor);
            sb.append(")");
            if (matchReturn) sb.append(ret == null ? "V" : ret.descriptor);
            return sb.toString();
        }

        static UserSignature intArity(int arity) {
            Signature sig = intSignature(arity);
            return new UserSignature(sig.params(), sig.ret(), true);
        }
    }

    final String descriptor;
    final String javaName;
    final int bits;
    final int slots;
    final long min;
    final long max;
    final Class<?> javaClass;
    final ValueType element;

    ValueType(String descriptor, String javaName, int bits, int slots, long min, long max,
              Class<?> javaClass, ValueType element) {
        this.descriptor = descriptor;
        this.javaName = javaName;
        this.bits = bits;
        this.slots = slots;
        this.min = min;
        this.max = max;
        this.javaClass = javaClass;
        this.element = element;
    }

    boolean isArray() { return element != null; }
    boolean isWide() { return this == LONG; }
    boolean isUnsignedElem() { return this == CHAR || this == CHAR_ARRAY; }

    static ValueType fromDescriptor(String desc) {
        for (ValueType t : values()) if (t.descriptor.equals(desc)) return t;
        return null;
    }

    static ValueType fromJavaName(String name) {
        String s = name.replaceAll("\\s+", "");
        for (ValueType t : values()) {
            if (t.javaName.equals(s) || t.descriptor.equals(s)) return t;
        }
        return null;
    }

    static ValueType fromNewArrayOperand(int operand) {
        return switch (operand) {
            case 4 -> BOOLEAN_ARRAY;
            case 5 -> CHAR_ARRAY;
            case 8 -> BYTE_ARRAY;
            case 9 -> SHORT_ARRAY;
            case 10 -> INT_ARRAY;
            case 11 -> LONG_ARRAY;
            default -> null;
        };
    }

    /** Parses a JVM method descriptor, returning null if any type is unsupported. */
    static Signature parseDescriptor(String desc, boolean allowVoidReturn) {
        if (desc == null || !desc.startsWith("(")) return null;
        int close = desc.indexOf(')');
        if (close < 0) return null;
        var params = new ArrayList<ValueType>();
        for (int i = 1; i < close; ) {
            String token;
            if (desc.charAt(i) == '[') {
                if (i + 1 >= close) return null;
                token = desc.substring(i, i + 2);
                i += 2;
            } else {
                token = desc.substring(i, i + 1);
                i++;
            }
            ValueType t = fromDescriptor(token);
            if (t == null) return null;
            params.add(t);
        }
        String retStr = desc.substring(close + 1);
        if (retStr.equals("V")) return allowVoidReturn ? new Signature(List.copyOf(params), null) : null;
        ValueType ret = fromDescriptor(retStr);
        return ret == null ? null : new Signature(List.copyOf(params), ret);
    }

    /** Parses either a JVM descriptor like "([II)I" / "([I)V" or Java style "(int[],int)int" / "(int[])void" / "(int[])". */
    static UserSignature parseUserSignature(String raw) {
        String s = raw.trim();
        Signature jvm = parseDescriptor(s, true);
        if (jvm != null) return new UserSignature(jvm.params(), jvm.ret(), true);
        if (!s.startsWith("(")) throw new IllegalArgumentException("invalid signature: " + raw);
        int close = s.indexOf(')');
        if (close < 0) throw new IllegalArgumentException("invalid signature: " + raw);
        String paramPart = s.substring(1, close).trim();
        var params = new ArrayList<ValueType>();
        if (!paramPart.isEmpty()) {
            for (String item : paramPart.split(",")) {
                ValueType t = fromJavaName(item);
                if (t == null) throw new IllegalArgumentException("unsupported type in signature: " + item.trim());
                params.add(t);
            }
        }
        String retPart = s.substring(close + 1).trim();
        if (retPart.startsWith("->")) retPart = retPart.substring(2).trim();
        if (retPart.isEmpty()) return new UserSignature(List.copyOf(params), null, false);
        if (retPart.equals("void") || retPart.equals("V")) {
            return new UserSignature(List.copyOf(params), null, true);
        }
        ValueType ret = fromJavaName(retPart);
        if (ret == null) throw new IllegalArgumentException("unsupported return type in signature: " + retPart);
        return new UserSignature(List.copyOf(params), ret, true);
    }

    static Signature intSignature(int arity) {
        var params = new ArrayList<ValueType>(arity);
        for (int i = 0; i < arity; i++) params.add(INT);
        return new Signature(List.copyOf(params), INT);
    }

    /** Formats a concrete runtime value into canonical readable/wire text. */
    String format(Object value) {
        if (value == null) return "null";
        if (!isArray()) {
            return this == CHAR ? Integer.toString((char) value) : value.toString();
        }
        int len = Array.getLength(value);
        var sb = new StringBuilder("[");
        for (int i = 0; i < len; i++) {
            if (i > 0) sb.append(", ");
            sb.append(element.format(Array.get(value, i)));
        }
        return sb.append("]").toString();
    }

    /** Parses canonical text back into a concrete Java primitive/array runtime value. */
    Object parseValue(String text) {
        if ("null".equals(text)) return null;
        if (!isArray()) {
            return switch (this) {
                case INT -> Integer.parseInt(text);
                case LONG -> Long.parseLong(text);
                case BOOLEAN -> Boolean.parseBoolean(text);
                case BYTE -> Byte.parseByte(text);
                case SHORT -> Short.parseShort(text);
                case CHAR -> (char) Integer.parseInt(text);
                default -> throw new AssertionError(this);
            };
        }
        if (!text.startsWith("[") || !text.endsWith("]")) throw new IllegalArgumentException("bad array: " + text);
        String body = text.substring(1, text.length() - 1).trim();
        String[] parts = body.isEmpty() ? new String[0] : body.split(",\\s*");
        Object arr = Array.newInstance(element.javaClass, parts.length);
        for (int i = 0; i < parts.length; i++) Array.set(arr, i, element.parseValue(parts[i]));
        return arr;
    }

    /** Formats a concrete runtime value as valid Java source code for JUnit tests. */
    String javaLiteral(Object value) {
        if (value == null) return "(" + javaName + ") null";
        if (!isArray()) {
            return switch (this) {
                case INT -> Integer.toString((int) value);
                case LONG -> value + "L";
                case BOOLEAN -> value.toString();
                case BYTE -> "(byte) " + value;
                case SHORT -> "(short) " + value;
                case CHAR -> "(char) " + (int) (char) value;
                default -> throw new AssertionError(this);
            };
        }
        int len = Array.getLength(value);
        var sb = new StringBuilder("new ").append(javaName).append("{");
        for (int i = 0; i < len; i++) {
            if (i > 0) sb.append(", ");
            sb.append(element.javaLiteral(Array.get(value, i)));
        }
        return sb.append("}").toString();
    }

    /** Converts a signed/unsigned 64-bit integer decoded from Z3 into the Java boxed value. */
    Object fromBits(long bitsVal) {
        return switch (this) {
            case INT -> (int) bitsVal;
            case LONG -> bitsVal;
            case BOOLEAN -> (bitsVal & 1L) != 0;
            case BYTE -> (byte) bitsVal;
            case SHORT -> (short) bitsVal;
            case CHAR -> (char) (bitsVal & 0xFFFFL);
            default -> throw new AssertionError(this);
        };
    }

    Object cloneValue(Object value) {
        if (value == null || !isArray()) return value;
        return switch (this) {
            case INT_ARRAY -> ((int[]) value).clone();
            case LONG_ARRAY -> ((long[]) value).clone();
            case BOOLEAN_ARRAY -> ((boolean[]) value).clone();
            case BYTE_ARRAY -> ((byte[]) value).clone();
            case SHORT_ARRAY -> ((short[]) value).clone();
            case CHAR_ARRAY -> ((char[]) value).clone();
            default -> throw new AssertionError(this);
        };
    }

    boolean valuesEqual(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (!isArray()) return Objects.equals(a, b);
        return switch (this) {
            case INT_ARRAY -> Arrays.equals((int[]) a, (int[]) b);
            case LONG_ARRAY -> Arrays.equals((long[]) a, (long[]) b);
            case BOOLEAN_ARRAY -> Arrays.equals((boolean[]) a, (boolean[]) b);
            case BYTE_ARRAY -> Arrays.equals((byte[]) a, (byte[]) b);
            case SHORT_ARRAY -> Arrays.equals((short[]) a, (short[]) b);
            case CHAR_ARRAY -> Arrays.equals((char[]) a, (char[]) b);
            default -> throw new AssertionError(this);
        };
    }
}
