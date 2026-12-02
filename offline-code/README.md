# Offline Spark code snapshot

This directory preserves the offline code supplied for analysis.

- `FeatureFitAndTransformNew.scala`: merged offline transform source from all five supplied batches.
- `DagPreprocess.scala`: DAG preprocessing implementation.
- `TransformParamModule.scala`: transform parameter module.

Set the task parameter `dagPropagateMissingInputs=true` to preserve missing BASE inputs in both driver and executor initialization. See the [online integration and shared input rules](../online-code/README.md) when enabling the matching model online.
