package com.example.featuredag.definition;

import java.util.Set;

public enum EntityScope {
    USER,
    SCENE,
    ITEM,
    TASK;

    public enum OnlineLevel { REQUEST, TASK, CANDIDATE }

    /** C6/C10：逻辑节点保留全部依赖域，在线输入和输出按其中最细一层对齐。 */
    public static OnlineLevel onlineLevel(Set<EntityScope> scopes) {
        if (scopes.contains(ITEM)) return OnlineLevel.CANDIDATE;
        if (scopes.contains(TASK)) return OnlineLevel.TASK;
        return OnlineLevel.REQUEST;
    }
}
