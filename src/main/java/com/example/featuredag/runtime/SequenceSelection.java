package com.example.featuredag.runtime;

public interface SequenceSelection {
    int size();
    int baseIndexAt(int logicalIndex);
}
