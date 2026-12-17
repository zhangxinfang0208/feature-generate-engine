package com.example.featuredag.operator.builtin;

import com.example.featuredag.operator.OperatorSequence;
import com.example.featuredag.operator.SequenceList;
import com.example.featuredag.operator.StringSequence;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 默认分隔符、首次出现顺序。返回 null 表示需要由两个原始算子处理。 */
public final class GroupedZip {
    private GroupedZip() {}

    public static List<String> tryEvaluate(Object a, Object b, int limit) {
        if (!plain(a) || !plain(b)) return null;
        List<?> left = (List<?>) a;
        List<?> right = (List<?>) b;
        if (left.size() != right.size()) return null;
        Map<Pair, Pair> counts = new LinkedHashMap<Pair, Pair>();
        Pair lookup = new Pair();
        for (int i = 0; i < left.size(); i++) {
            Object x = left.get(i);
            Object y = right.get(i);
            if (!(x instanceof String) || !(y instanceof String)) return null;
            lookup.left = (String) x;
            lookup.right = (String) y;
            // 有分隔符时不同二元组可能拼成同一个字符串，必须按原字符串分组。
            if (lookup.left.indexOf('#') >= 0 || lookup.right.indexOf('#') >= 0) return null;
            Pair found = counts.get(lookup);
            if (found != null) {
                found.count++;
            } else if (counts.size() < limit) {
                counts.put(lookup, lookup);
                lookup = new Pair();
            }
        }
        // 超过输出上限的分组无需保存，但保留组在尾部出现时仍会计数。
        Pair[] ordered = counts.values().toArray(new Pair[counts.size()]);
        return new StringSequence(ordered.length, i -> {
            Pair pair = ordered[i];
            return pair.left + "#" + pair.right + "#" + pair.count;
        });
    }

    private static boolean plain(Object x) {
        return x instanceof List<?> && (!(x instanceof OperatorSequence) || x instanceof SequenceList<?>);
    }

    private static final class Pair {
        String left;
        String right;
        int count = 1;
        @Override public int hashCode() { return 31 * left.hashCode() + right.hashCode(); }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Pair)) return false;
            Pair p = (Pair) other;
            return left.equals(p.left) && right.equals(p.right);
        }
    }
}
