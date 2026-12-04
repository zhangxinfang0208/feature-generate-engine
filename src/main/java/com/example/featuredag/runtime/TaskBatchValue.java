package com.example.featuredag.runtime;

import com.example.featuredag.definition.ValueShape;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** Online task batch value; one element belongs to one task instance. */
public final class TaskBatchValue implements ValueHandle {
    private final List<Object> values;
    private final ValueShape elementShape;

    public TaskBatchValue(List<?> values, ValueShape elementShape) {
        Objects.requireNonNull(values, "values");
        this.values = Collections.unmodifiableList(new ArrayList<Object>(values));
        this.elementShape = Objects.requireNonNull(elementShape, "elementShape");
    }

    private TaskBatchValue(List<Object> values, ValueShape elementShape, boolean trusted) {
        this.values = Collections.unmodifiableList(values);
        this.elementShape = Objects.requireNonNull(elementShape, "elementShape");
    }

    static TaskBatchValue owned(List<Object> values, ValueShape elementShape) {
        return new TaskBatchValue(Objects.requireNonNull(values, "values"), elementShape, true);
    }

    public List<Object> values() { return values; }
    public ValueShape elementShape() { return elementShape; }
    public int size() { return values.size(); }
    public Object valueAt(int index) { return values.get(index); }

    @Override public ValueShape shape() { return elementShape; }
    @Override public Object raw() { return values; }
}
