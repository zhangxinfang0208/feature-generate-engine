package com.example.featuredag.runtime;

import com.example.featuredag.api.FeatureDagEngine;
import com.example.featuredag.api.InitOptions;
import com.example.featuredag.api.OnlineBatchGenerateRequest;
import com.example.featuredag.api.OnlineBatchGenerateResult;
import com.example.featuredag.api.OnlineRequestGroup;
import com.example.featuredag.physical.ExecutionEnvironment;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;

public final class ProjectedZipRowsTest {
    private static final String CONFIG = ("{'feature_set_name':'projected_zip','version':'1','features':["
            + "{'name':'labels','definition_type':'BASE','type':'STRING','entity_scopes':['USER'],'value_shape':'SEQUENCE'},"
            + "{'name':'raw','definition_type':'BASE','type':'STRING','entity_scopes':['ITEM'],'value_shape':'SEQUENCE'},"
            + "{'name':'out','definition_type':'DERIVED','type':'STRING','value_shape':'SEQUENCE',"
            + "'expression':'zip_concat(labels,to_bigint(raw))','output_policy':'OUTPUT','dft':'fallback'}]}")
            .replace('\'', '"');

    @Test
    public void restoresCandidateRowsAcrossGroupsAfterMissingAndInheritedFailures() {
        FeatureDagEngine engine = FeatureDagEngine.init(CONFIG, InitOptions.builder()
                .environment(ExecutionEnvironment.ONLINE).propagateMissingInputs(true)
                .targetFeatures(Collections.singleton("out")).build());
        List<OnlineRequestGroup> groups = new ArrayList<OnlineRequestGroup>();
        for (int g = 0; g < 3; g++) {
            List<Map<String, List<?>>> rows = new ArrayList<Map<String, List<?>>>();
            for (int i = 0; i < 155; i++) {
                if (g == 1 || i == 129) {
                    rows.add(Collections.<String, List<?>>emptyMap());
                } else {
                    rows.add(Collections.<String, List<?>>singletonMap(
                            "raw", Collections.singletonList(i == 132 ? "bad" : String.valueOf(i))));
                }
            }
            groups.add(new OnlineRequestGroup("group" + g, Collections.<String, List<?>>singletonMap(
                    "labels", Collections.singletonList("g" + g)), rows));
        }
        OnlineBatchGenerateResult result = engine.generateBatch(new OnlineBatchGenerateRequest("projected", groups));
        assertEquals(3, result.groupResults().size());
        for (int g = 0; g < 3; g++) {
            List<Map<String, List<?>>> rows = result.groupResults().get(g).candidateFeatureValues();
            assertEquals(155, rows.size());
            for (int i = 0; i < rows.size(); i++) {
                String expected = g == 1 || i == 129 || i == 132 ? "fallback" : "g" + g + "#" + i;
                assertEquals("group " + g + " row " + i, Collections.singletonList(expected), rows.get(i).get("out"));
            }
        }
    }
}
