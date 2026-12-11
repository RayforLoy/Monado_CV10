# Monado CV10 静态性能审查

基线为 Monado CV10 v0.1.4-rc.13（`b910b69`）。审查范围包括 Pocket XR 的 Monado 兼容桥接、Android 合成与呈现，以及 CF20、手机手柄和常驻后台工作。

## 代码改动

| 路径 | 旧版开销 | 改动 |
| --- | --- | --- |
| Pocket XR 双目画布 | 普通兼容模式每次显示提交都获取交换链图像，并重画一次整个 SBS 画布 | 仅在捕获时间戳变化时绘制并释放新图像。OpenXR 图层仍逐帧提交，定位、回正和重投影沿用各自路径。会话重进时重新标记首帧 |
| GLES 捕获拷贝 | 双目画布填满目标，驱动仍可能载入旧的 GPU 图块颜色 | 在覆盖前通过 `glInvalidateFramebuffer` 放弃旧颜色内容。四视图只提交已完全覆盖的区域 |
| Vulkan 外显时序 | 有时序记录时先查询数量、再分配堆数组读取。CV10 在合成前还会连续读取两次 | 以栈上缓冲区分批读取，处理 `VK_INCOMPLETE` 和错误。保留显示帧预测、渲染前的晚期姿态和呈现后的反馈 |
| GPU 同步 | 整队列等待成功以后，下一次提交仍会等待上一帧已完成的 fence | 仅在成功等待整队列后清掉该 fence 的待等待状态 |
| CF20 | 有新鲜报告时每 4 ms 轮询 JNI，中间重复读取同一份报告 | BLE 报告和断开事件直接唤醒消费线程。20 ms 超时用于没有 BLE 更新时刷新设置及跨手按键。保留批次重建、300 Hz 插值和一帧缓冲逻辑 |
| 手机手柄 | 每次传感器回调都转换旋转矩阵，计算已经没有调用者的 yaw/pitch，并重新计算回正基准 | 只在回正或旋转方向变化时计算矩阵和基准。采样请求、瞄准与握持四元数、实体键和触摸行为沿用现有逻辑 |

交换链复用依据 [OpenXR xrEndFrame](https://registry.khronos.org/OpenXR/specs/1.1/man/html/xrEndFrame.html)。时序查询依据 [Vulkan vkGetPastPresentationTimingGOOGLE](https://docs.vulkan.org/refpages/latest/refpages/source/vkGetPastPresentationTimingGOOGLE.html)。

## 主机验证

- Android arm64 发布配置构建、发布关键 Lint、10 项现有主机单测、APK v2/v3 签名和 16 KiB 对齐通过。
- 用真实捕获提交方法模拟 90 次提交和 30 张不同源图，GLES 拷贝执行 30 次。另检查会话重进首帧及 AHardwareBuffer 零拷贝路径。Vulkan 桩驱动覆盖空回报、单批、40 条跨批记录、驱动错误及空 `VK_INCOMPLETE`。
- 在主机上重复五轮 CF20 新报告唤醒、断开、超时、中断、批次顺序及溢出检查。用 8,000 组旋转输入和原算法对照，手机瞄准、握持及手臂基准逐项一致。模拟输入中的矩阵转换从 8,000 次降至 180 次。

本地对照包 `Monado-CV10-rc.13-static-perf-arm64-v8a.apk` 沿用基线包名、签名和版本码 116。APK、构建日志和主机对照材料位于主项目的 `.research/cv10-static-performance/`。APK SHA-256 为 `ffbd6be3622b6fa0cac6ef87e9ce75d5febf0850ef31617f2598790648063bc3`。

## 后续实机对照

使用同一 Fold7、接线、CV10 模式、应用场景及相近温度。Pocket XR 的静止页面与连续移动各跑一轮，记录 `copied/reused`、GPU 耗时和外显实际呈现间隔。原版 Hello XR 用手机与 CF20 同动，检查 BLE 到达至 OpenXR 姿态可用的时间，以及虚拟手柄跨手按键、回正、休眠和重连。功耗需在相同亮度、刷新率和充电状态下对比；主机结果只量化了执行工作量。

合成器仍在每次呈现后等待整条 GPU 队列。进一步缩小等待范围时，需一起验证交换链同步、调试镜像与每帧共享资源的寿命。CV10 的 HID 追踪、佩戴查询和原版 Pocket XR 的本机 IMU 转发频率继续沿用基线，调整这些频率会直接改变输入或开屏响应。
