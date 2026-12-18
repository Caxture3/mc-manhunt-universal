# API 1.3.0 对局恢复

服务入口、插件依赖和注册方式沿用 [API 1.1 指南](extension-api-1.1.md)。编译时引用 1.3.0 的 `manhunt-universal-api` 与 `manhunt-universal-api-paper`，保持 `compileOnly`。恢复能力由服务端提供，追踪协议仍为 3。

## 声明扩展依赖

`ManhuntUniversalApi.recovery()` 是新增的默认方法。未提供恢复能力的实现会抛出 `UnsupportedOperationException`。兼容旧 SDK 的扩展可以先按名称探测能力，再延迟加载使用 1.3 类型的类，避免在旧服直接解析新枚举、事件或接口。

```java
boolean supported = api.capabilities().stream().anyMatch(c -> c.name().equals("RECOVERY"));
```

只面向 1.3 的扩展可用 `api.capabilities().contains(Capability.RECOVERY)`。能力表示服务支持该接口。用 `api.recovery().status()` 查询当前阶段 `phase`、详情 `detail`、可选最近采集时间 `latest`、字节数 `bytes` 和跳过次数 `skips`。即使暂未启用采集，也应在插件启用时声明依赖。

每个有效的 `ExtensionRegistration` 都要选择一种声明。声明绑定父句柄，关闭子句柄会撤回声明，关闭父句柄或停用插件会清理所有子注册。重复声明返回 `CONTROL_CONFLICT`。

| 情况 | 调用 |
| --- | --- |
| 无独立局内状态，或仅依赖冻结配置 | `api.recovery().stateless(owner)` |
| 有计时器、任务、强制追踪意图等局内状态 | `api.recovery().register(owner, 1, provider)` |

第二个参数是正整数数据格式版本，独立于插件发布版本。检查返回的 `ExtensionResult<ExtensionHandle>`。任何有效注册没有声明时，核心拒绝本次扩展采集。恢复时要求有效注册集合、注册 ID、所属插件名、控制域集合、声明类型及数据版本全部匹配。即使无状态也不能缺席。通过校验后换用同 ID 的新注册句柄会中止本次恢复。

## 快照与回调

四种回调都在主线程执行。只处理内存数据，避免磁盘、网络和阻塞等待。回调内的公开写操作返回 `BUSY`。用异常报告失败。

1. `capture(context)` 读取当前局，返回 `new RecoverySnapshot(owner.id(), 1, bytes)`。构造与读取时都会复制字节，单份最多 1 MiB。采集时新旧 UUID 相同。计时器保存剩余时间，避免把停服、恢复和恢复倒计时算入游戏时间。
2. `validate(context, snapshot)` 只读校验完整内容，例如时间范围、长度、枚举和任务标识。所有扩展校验完才进入准备事件。
3. `restore(context, snapshot)` 将状态绑定到 `context.newSessionId()`。改动前保存撤销所需的旧值。恢复倒计时期间暂停自有调度。
4. `undo(context, snapshot)` 按应用的逆序撤销，包含执行到一半抛错的提供方。一个撤销失败后仍会尝试其余撤销，失败将报告给核心。撤销必须能处理只写入部分状态的情况。

`RecoveryContext` 提供来源局 UUID、目标局 UUID、采集时间 `savedAt`、当前阶段 `stage` 和恢复倒计时秒数 `countdownSeconds`。扩展只接触自己的载荷。扩展归档共用 8 MiB 上限，包含依赖信息和冻结配置。不要保存 Java 对象图、回调、插件句柄、菜单授权、旧修订号或世界实例。

扩展注册的 `NEXT_MATCH` 根配置随恢复点自动冻结。恢复前校验键集合和类型，提供方应用时 `effectiveValue()` 已反映恢复点的值。`savedValue()`、`nextMatchValue()`、`IMMEDIATE` 及扩展存储保持当前值。配置定义或校验器与旧值不兼容会拒绝恢复。扩展持久存储和第三方系统中的副作用仍由扩展管理。

## Paper 事件

| 事件 | 处理时机 |
| --- | --- |
| `MatchRecoveryPreparingEvent` | 预检通过、应用前。可取消，读取 `getContext()` 和 `getCountdownSeconds()` |
| `MatchRecoveryRestoredEvent` | 核心和扩展已应用，仍需等待恢复运行 |
| `MatchRecoveredEvent` | 恢复运行。下一 tick 再发起 API 写操作 |
| `MatchRecoveryFailedEvent` | 发生拒绝或失败。读取 `getReason()` 和 `isRolledBack()`。无法确定恢复点时 `getContext()` 为空 |

以恢复事件区分续玩和新开局。重新申请强制追踪时，检查新的对局 UUID、参与者和淘汰状态，重新取得 match 与 control 修订号。详见 [API 1.2 追踪控制指南](extension-api-1.2.md)。

## 可编译示例

[RecoveryExample](../examples/api-1.1/src/main/java/example/mhu/RecoveryExample.java) 保存角色轮换剩余 tick 和一个强制追踪村庄的任务。它在恢复完成后继续倒计时，并通过 [TrackingControlExample](../examples/api-1.1/src/main/java/example/mhu/TrackingControlExample.java) 重建任务。示例仅供扩展选择启用，核心默认角色固定。

在插件的 `onEnable` 中获取服务后，注册具有 `ROLES` 和 `TRACKING` 独占域的扩展，保留父注册用于停用清理。

```java
var options = new ExtensionOptions("example:rotation", Set.of(ControlDomain.ROLES, ControlDomain.TRACKING));
registration = api.register(this, options).registration().orElseThrow();
new RecoveryExample(this, api, registration);
```

示例假设从新开局开始运行。若扩展还支持服务器正常重启续局，需要另行保存其运行状态。用 `./gradlew :api-paper:compileExamplesJava` 验证示例编译。
