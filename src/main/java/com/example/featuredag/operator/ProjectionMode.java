package com.example.featuredag.operator;

/** 选取序列元素后对各列执行的操作。 */
public enum ProjectionMode {
    DELTA(SequenceMatchSemantic.DELTA),
    ZIP(SequenceMatchSemantic.ZIP);

    private final SequenceMatchSemantic semantic;

    ProjectionMode(SequenceMatchSemantic semantic) {
        this.semantic = semantic;
    }

    public SequenceMatchSemantic semantic() {
        return semantic;
    }
}
