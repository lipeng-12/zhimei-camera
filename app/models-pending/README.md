# 待接入模型（不打包进 APK）

本目录**不在 assets 下**，因此不会被打进 APK。

## pose_landmark_lite.tflite（2.69MB，MediaPipe BlazePose 33 关键点）

- 用途：第二阶段「精细人像姿势引导」（站姿/手臂/手势），比当前的
  pose_detection（只管人体框 + 4 虚拟关键点）细得多。
- 为何暂不接入：它的后处理需要 heatmap(64x64x39) 反卷积 + offset 回归 +
  ROI 旋转反变换，复杂度高且必须真机反复调试；先放着，等第一阶段真机验收通过再上。
- **接入时**：把本文件移动到 app/src/main/assets/models/ 下，再写加载与后处理代码。
