package com.example.featuredag.operator.builtin;

/** 编译期固定常量。复用各算子的数值规则，动态基准时间与历史值仅在执行期间传入。 */
public final class TimeBucketKernel {
    private final CalculateDeltaSequenceOperator.DeltaOptions options;
    private final Number addend;
    private final double logBase;
    private final double upperBound;

    public TimeBucketKernel(Object config, Number addend, Number base, Number limit) {
        this.options = config == null ? CalculateDeltaSequenceOperator.DeltaOptions.defaults()
                : CalculateDeltaSequenceOperator.DeltaOptions.from(config);
        this.addend = addend;
        double b = OperatorSupport.finiteDouble(base, "log_base base");
        LogBaseOperator.validateBase(b);
        this.logBase = Math.log(b);
        this.upperBound = OperatorSupport.finiteDouble(limit, "log_base upbound");
        LogBaseOperator.validateUpbound(upperBound);
    }

    public double baseTime(Object value) {
        return OperatorSupport.finiteDouble(value, "calc_delta_seq base");
    }

    /** 返回 Long 或失败信息。故障与具体候选分离，阶段编号按 slice、delta、add、log、cast 排列。 */
    public Object bucket(Object value, double base, int index) {
        int stage = 1;
        try {
            double delta = options.convert(value, base, index);
            stage = 2;
            double adjusted = (Double) AddOperator.sum(delta, addend);
            stage = 3;
            double log = LogBaseOperator.logarithm(adjusted, logBase, upperBound);
            stage = 4;
            return Long.valueOf(OperatorSupport.truncatedLong(log, "to_bigint"));
        } catch (IllegalArgumentException error) {
            return new Failure(stage, index, error);
        }
    }

    public static final class Failure {
        private final int stage;
        private final int index;
        private final IllegalArgumentException cause;

        private Failure(int stage, int index, IllegalArgumentException cause) {
            this.stage = stage;
            this.index = index;
            this.cause = cause;
        }
        public int stage() { return stage; }
        public IllegalArgumentException cause() { return cause; }
        public boolean needsLocalIndex(int local) { return stage == 1 && index != local; }
    }
}
