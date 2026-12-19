package javadiff;

import java.util.ArrayList;
import java.util.List;

/** Inclusive numeric value domain for a primitive parameter or array elements. */
record Domain(long min, long max) {
    Domain {
        if (min > max) throw new IllegalArgumentException("domain min must be <= max: [" + min + "," + max + "]");
    }

    static Domain full(ValueType type) {
        return new Domain(type.min, type.max);
    }

    boolean isFull(ValueType type) {
        return min == type.min && max == type.max;
    }

    boolean contains(long v) {
        return v >= min && v <= max;
    }

    static Domain intersect(long min, long max, ValueType type) {
        if (min > max) throw new IllegalArgumentException("--min must be <= --max");
        long lo = Math.max(min, type.min);
        long hi = Math.min(max, type.max);
        if (lo > hi) {
            throw new IllegalArgumentException("domain [" + min + "," + max + "] is empty for " + type.javaName);
        }
        return new Domain(lo, hi);
    }

    static List<Domain> resolve(ValueType.Signature sig, Long globalMin, Long globalMax, String domainsSpec) {
        List<ValueType> params = sig.params();
        if (domainsSpec != null) {
            if (globalMin != null || globalMax != null) {
                throw new IllegalArgumentException("use either --domains or --min/--max, not both");
            }
            String[] tokens = domainsSpec.isEmpty() ? new String[0] : domainsSpec.split(",", -1);
            if (tokens.length != params.size()) {
                throw new IllegalArgumentException("--domains expects " + params.size() + " ranges, got " + tokens.length);
            }
            var list = new ArrayList<Domain>(params.size());
            for (int i = 0; i < params.size(); i++) {
                list.add(parseToken(tokens[i].trim(), params.get(i)));
            }
            return List.copyOf(list);
        }
        var list = new ArrayList<Domain>(params.size());
        for (ValueType p : params) {
            long lo = globalMin != null ? globalMin : p.min;
            long hi = globalMax != null ? globalMax : p.max;
            list.add(intersect(lo, hi, p));
        }
        return List.copyOf(list);
    }

    private static Domain parseToken(String token, ValueType type) {
        if (token.equals("*")) return full(type);
        int sep = token.indexOf("..");
        if (sep < 0) throw new IllegalArgumentException("expected lo..hi or * in --domains, got " + token);
        long lo = parseLong(token.substring(0, sep).trim(), "--domains");
        long hi = parseLong(token.substring(sep + 2).trim(), "--domains");
        if (lo > hi) throw new IllegalArgumentException("--domains range min must be <= max: " + token);
        if (lo < type.min || hi > type.max) {
            throw new IllegalArgumentException("domain " + token + " out of range for " + type.javaName);
        }
        return new Domain(lo, hi);
    }

    static long parseLong(String text, String flag) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(flag + " expects a signed 64-bit integer");
        }
    }

    @Override
    public String toString() {
        return "[" + min + "," + max + "]";
    }
}
