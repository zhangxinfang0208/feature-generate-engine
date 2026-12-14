# Offline Spark code snapshot

This directory preserves the offline code supplied for analysis.

- `FeatureFitAndTransformNew.scala`: merged offline transform source from all five supplied batches.
- `DagPreprocess.scala`: DAG preprocessing implementation.
- `TransformParamModule.scala`: transform parameter module.

Build the training and serving applications against the same engine JAR. For the current online bridge, use a main build that includes [PR #65](https://github.com/zhangxinfang0208/feature-generate-engine/pull/65) and [PR #59](https://github.com/zhangxinfang0208/feature-generate-engine/pull/59). The adapters use the `BaseInputAdapter` and `InitOptions.Builder.propagateMissingInputs` APIs. Make this JAR available on the Spark driver and executors.

Set the Spark task parameter `dagPropagateMissingInputs=true` and the online engine option `propagateMissingInputs(true)` for the same model version. Both options default to false. See the [online integration and shared input rules](../online-code/README.md).
