package com.example.featuredag.operator;

import java.util.Arrays;
import java.util.List;

/**
 * 一个绑定的结果底表。写入器仅由 Batch 持有，输出投影只握有数组和不可变下标。
 * 计算函数每次读取当前行，不能捕获首行切片。成功标记由 BatchPositionReuse 统一维护。
 */
public abstract class PositionBuffer {
    public interface ObjectAt { Object compute(List<Object> row, int index); }
    public interface StringAt { String compute(List<Object> row, int index); }
    public interface DoubleAt { double compute(List<Object> row, int index); }
    public interface LongAt { long compute(List<Object> row, int index); }

    private final SequenceList<?> results;

    private PositionBuffer(SequenceList<?> results) {
        this.results = results;
    }

    abstract void seed(int position, Object value);
    abstract void compute(int position, List<Object> row, int index);

    SequenceList<?> project(SequenceList.Selection<?> input) {
        return input.project(results);
    }

    /** 字符串按位置写入独占数组，投影可以在公共输出边界共享已截断的只读快照。 */
    public static PositionBuffer strings(int size, StringAt kernel) {
        String[] values = new String[size];
        SequenceList<String> base = SequenceList.borrowed(Arrays.asList(values));
        return new PositionBuffer(base) {
            @Override void seed(int position, Object value) { values[position] = (String) value; }
            @Override void compute(int position, List<Object> row, int index) {
                values[position] = kernel.compute(row, index);
            }
            @Override SequenceList<?> project(SequenceList.Selection<?> input) {
                return input.projectStrings(base);
            }
        };
    }

    public static PositionBuffer objects(int size, ObjectAt kernel) {
        Object[] values = new Object[size];
        return new PositionBuffer(SequenceList.borrowed(Arrays.asList(values))) {
            @Override void seed(int position, Object value) { values[position] = value; }
            @Override void compute(int position, List<Object> row, int index) {
                values[position] = kernel.compute(row, index);
            }
        };
    }

    public static PositionBuffer doubles(int size, DoubleAt kernel) {
        SequenceList.DoubleBase base = new SequenceList.DoubleBase(size);
        return new PositionBuffer(base) {
            @Override void seed(int position, Object value) { base.values[position] = (Double) value; }
            @Override void compute(int position, List<Object> row, int index) {
                base.values[position] = kernel.compute(row, index);
            }
        };
    }

    public static PositionBuffer longs(int size, LongAt kernel) {
        SequenceList.LongBase base = new SequenceList.LongBase(size);
        return new PositionBuffer(base) {
            @Override void seed(int position, Object value) { base.values[position] = (Long) value; }
            @Override void compute(int position, List<Object> row, int index) {
                base.values[position] = kernel.compute(row, index);
            }
        };
    }
}
