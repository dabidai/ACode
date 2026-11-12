# 终端窗口缩放、显示与死锁问题总结

本文合并终端缩放诊断、修复经验及锁顺序审查，保留问题原因、方案取舍和维护约束。历史中间方案与当前实现分开说明，历史记录中的“尚未修复”不代表当前状态。

## 问题范围

| 现象 | 原因 | 处理原则 |
|---|---|---|
| 缩放后模式行、横线重复，输入框错位或覆盖历史 | Windows 先回流字符，JLine 内部光标模型仍按旧几何绘制；多个绘制者互相干扰 | 输入编辑与物理屏幕绘制分工，屏幕由统一绘制器负责 |
| 输入中出现 `;;3R` 等控制序列残字 | CPR 光标查询响应与用户按键共用输入流，被 JLine 当作输入 | 活动读取期间不发送 CPR，不额外消费 terminal reader |
| 放大后输入区异常增高，缩小后反复出现页眉 | 尺寸轮询线程和 JLine WINCH 信号处理同时重绘 | 一次尺寸变化只有一条受控重绘链 |
| 多行编辑时上一行消失、边线位置不对 | 输入区动态增高反复改变滚动区域，终端与程序的布局记账失步 | 编辑全文留在缓冲区，布局统一计算，仅裁剪显示窗口 |
| 缩放或编辑时界面卡死 | 输入路径与信号路径以相反顺序获取 JLine lock 和 reader monitor | 统一加锁顺序，覆盖信号、重绘和清理入口 |
| 退出时出现 `Terminal has been closed` | 终端已关闭，状态区或绘制器随后仍尝试恢复屏幕 | 先恢复终端状态，再关闭底层 Terminal |
| Windows 启动时报告找不到 `infocmp` | 空白 `TERM` 被当作有效终端名称，或 Windows 能力表未正确注册 | 区分空白值、显式设置和自动选择，使用内置 Windows 能力表 |

## 缩放为何容易破坏布局

旧实现由 JLine 多行 prompt 绘制输入框上半部，再由 `Status` 绘制下半部。应用还使用 `BottomAnchor` 在每轮输入开始前计算钉底位置。窗口尺寸在读取过程中变化后，提示符宽度、终端物理折行、底部偏移与 JLine `Display` 的光标位置可能分别停留在不同状态。

活动 `readLine()` 会临时安装自己的 WINCH handler，读取结束后才恢复原 handler。只在应用外围注册尺寸回调，不能保证活动输入时同步更新 prompt 和页脚。

窗口缩窄还会把原来的一条长分隔线折成多行。只统计字符串中的换行符，无法得到实际占屏行数。若应用手动移动真实光标，而 JLine 随后仍按旧 `Display.cursorPos` 输出相对移动，每次 WINCH 都可能留下新的旧帧残影。

## 试过但不应重新引入的方案

| 历史方案 | 暴露的问题 | 留下的结论 |
|---|---|---|
| 用 ANSI CPR 查询实际光标，再重锚定输入框 | 查询响应污染正在编辑的内容；虚拟终端未模拟响应时容易漏报 | 输入流只有一个消费者，不能在活动读取中追加 CPR 查询 |
| 以 120ms watcher 轮询尺寸，并用 JNA 查询 Windows 光标 | 避开输入流竞争后，仍与 JLine WINCH 构成双重重绘 | 原生光标查询不能解决绘制所有权冲突，删除轮询路径 |
| 统一到 WINCH，但在上游重绘前手动移动光标 | 真实光标与 JLine 内部记账分叉，出现阶梯状重复页眉 | 光标移动与模型更新必须属于同一绘制链 |
| 只更新 prompt，并让旧 pin/unpin 偏移失效 | 输入可完整提交，但 Windows 多行 prompt 仍残留边框 | 输入正确与视觉正确是两个独立条件 |
| 改成严格单行提示符 | 不符合五层底部输入框、多行向上展开的产品要求 | 不能靠删减已确认交互来宣布修复 |
| 仅升级到 JLine 3.30.16 | WINCH 重建 Display 后仍不能抹除真实终端回流留下的旧帧 | 升级依赖不能替代应用层统一绘制 |
| 把五层框交给 Status，编辑时动态改变其高度 | 滚动区域变化导致多行输入显示被遮挡 | Status 阶段改用稳定预留区域；后续全屏路径由统一布局处理 |

早期还提出过“活动读取期间绝不清屏”。后续真机排查推翻了这一绝对限制：清理回流并从应用保存的历史重绘，可以消除残影。应禁止的是不受控的外部绘制和输入流竞争，而不是所有统一重绘。

## 绘制方案的演进与当前实现

历史修复曾将模式行、上边线、输入内容、下边线和模型信息统一交给底部 `Status`。编辑区使用稳定预留空间，缩放时从 `OutputPane` 重放应用对话，避免反复改变状态区高度。该阶段优先保留原生 CMD 的 QuickEdit 鼠标拖选，接受原生滚轮移动整个视口的取舍。

当前全屏路径进一步分离输入编辑和物理绘制：

- `InputPane` 保留 JLine 的按键、历史、补全和编辑缓冲，在全屏模式通过 `EditorTerminal` 包装底层终端。
- `EditorTerminal` 将 JLine 输出送入空接收器，屏蔽其独立物理绘制，并使光标查询返回不可用。
- `ScreenRenderer` 是全屏模式的物理屏幕输出入口，不使用 `Status` 或滚动区域；根据终端尺寸统一组合历史、输入和覆盖层。
- `TranscriptViewport` 管理应用历史视口；补全候选也交给统一覆盖层，避免 JLine 独立菜单再次争用屏幕。
- 全屏 WINCH 路径在输入锁内更新尺寸并提交编辑状态，由统一绘制器重画。旧动态 prompt 和 Status frame 路径仍保留兼容行为，不能当作全屏主路径的说明。

因此，“全部由 Status 绘制”“所有 Windows 终端关闭鼠标捕获”属于历史阶段结论，不能直接套用当前全屏模式。全屏模式的滚动和复制应以当前 `InputPane`、`ScreenRenderer` 与命令实现为准。

## 死锁原因与统一锁顺序

旧路径形成了等待环：

```text
输入线程：JLine lock → reader monitor
信号线程：reader monitor → JLine lock
```

JLine 3.30.16 的 `LineReaderImpl.lock` 是继承可用的 `protected final ReentrantLock`。修复复用这把锁，不另加应用绘制锁：`handleSignal` 先取 JLine lock，再进入上游同步信号方法；`redisplay` 同样复用 JLine lock，避免相反顺序。

固定方向为：

```text
JLine lock → reader monitor（进入上游同步信号方法时）
JLine lock → ScreenRenderer → OutputPane
JLine lock → Status / 终端输出（兼容 frame 路径）
```

| 状态或入口 | 保护与调用约束 |
|---|---|
| 编辑缓冲、尺寸、prompt、自定义 redisplay | 与上游按键编辑共用 JLine lock |
| frame 供应器、frameLines、frameCursor、historyOffset、重绘标记 | 初始化、信号、绘制、鼠标与 finally 清理使用同一输入锁 |
| 补全缓冲及覆盖层 | 持 JLine lock；进入 renderer 时保持输入锁在前 |
| 动态 prompt 与 footer 回调引用 | 安装、捕获、清理同锁；捕获后的 footer 回调在本次信号临界区外执行 |
| resizedDuringLastRead | 锁内写入，以 volatile 支持主循环锁外读取；每轮读取前复位 |
| ScreenRenderer 引用 | 输入线程启动前装配，不支持运行中并发更换 |
| OutputPane | 只提供同步数据快照，不反向调用 reader 或 renderer |

等待用户输入时不能在 `readLine()` 外层持续持有输入锁。mode、footer、history 等供应器必须是同步、非阻塞快照，不得等待另一线程执行 reader 操作；renderer 和终端输出对象也不能建立反向 reader 调用链。

同线程可重入不代表跨线程等待安全。若调用者在更外层已经持有上游锁，footer 回调仍受其调用环境限制，不能据此承诺任意跨线程同步回调都可用。输入读取保持单一输入者。

## 生命周期、兼容与边界

- 终端关闭前先恢复绘制器、鼠标状态、光标及终端模式。当前 `AcodeTerminal.close()` 先关闭 screen，再关闭 Terminal。
- 在旧 Status frame 路径中，高度低于 6 行时走降级，不在上游降级后重画旧 frameLines；窗口恢复后重新构造布局。
- 输入全文与可见输入行分开管理。超出编辑区容量时显示光标附近部分，不能通过裁剪修改缓冲中的原文。
- `OutputPane` 默认保留最近 2000 行。重绘只能使用应用仍保存的历史，不能声称恢复已丢弃内容；旧清屏方案还可能清除启动 ACode 前的 shell 回滚。
- Windows 环境变量名比较应忽略大小写。稳定性排查中，测试曾将 `SYSTEMDRIVE` 误判为未列入 `SystemDrive` 白名单；这属于比较语义错误，不代表子进程环境隔离失效。
- 空白 `TERM` 应按未指定处理；显式指定但不具备交互能力的终端需要按能力降级或拒绝。开发工具提供的命令 PTY 不能自动等同真实 Windows 终端。

虚拟终端能检查输入和尺寸事件，却不能完整重现 Windows 回流、CPR 回送及 QuickEdit。历史报告的成功只说明当时方案覆盖了记录中的场景，不能替代当前版本的真机行为判断；本文不保留测试计数和逐轮执行日志。

## 源码导航

- [ResizeAwareLineReader](../../src/main/java/com/acode/ui/ResizeAwareLineReader.java)：输入锁、信号处理、兼容 frame 及清理边界。
- [InputPane](../../src/main/java/com/acode/ui/InputPane.java)：编辑入口、按键与补全模式。
- [EditorTerminal](../../src/main/java/com/acode/ui/EditorTerminal.java)：隔离 JLine 物理输出。
- [ScreenRenderer](../../src/main/java/com/acode/ui/ScreenRenderer.java)：全屏绘制、尺寸变化与退出恢复。
- [OutputPane](../../src/main/java/com/acode/ui/OutputPane.java)：应用输出快照及历史上限。
- [AcodeTerminal](../../src/main/java/com/acode/ui/AcodeTerminal.java)：终端能力、Windows 类型与资源关闭。
