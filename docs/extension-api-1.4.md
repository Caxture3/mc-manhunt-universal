# 扩展 API 1.4 · 任务追踪、平局与定位查询

适用于 Manhunt Universal 1.1.8、SDK 1.4.0。客户端继续使用选择协议 3。参见[可编译的任务示例](../examples/api-1.1/src/main/java/example/mhu/TaskApiExample.java)。

## 任务期间限定可选目标

扩展注册时申请独占 `TRACKING` 控制域。双方角色均可在主手使用指南针，Fabric 和原版 Dialog 共用同一份有序列表。下例只允许选择下界要塞和堡垒遗迹。

```java
var match = api.matches().current().orElseThrow();
var ctx = new MutationContext(owner, match.id(), match.revision(), "nether-task");
var control = api.tracking().control();
var revision = control.snapshot(playerId).orElseThrow().revision();
var mutation = new TrackingControlMutation(new TrackingMutation(ctx, playerId), revision);
var choices = List.of("core:nether_fortress", "core:bastion_remnant");
var grant = control.apply(mutation, TrackingOverrideRequest.selectable(choices));
```

- 列表允许 1～32 个不同的已注册目标。授权独立于默认指南针开关和解锁时间，仍遵守淘汰、待重置、猎人等待和功能接管限制。对目录的要求可用 `TrackingMutation` 的第三个参数指定修订号。
- 检查 `grant.successful()` 后保存 `grant.value().orElseThrow()` 返回的句柄。任务结束时在主线程调用句柄的 `close()`。替换授权、角色变化、淘汰、目标注销、对局结束或扩展注销会撤销旧授权。旧句柄无法清除新授权。
- `control.snapshot(playerId)` 在 `SELECTABLE` 模式下提供 `selectableTargets()` 和当前选择 `targetId()`。重复点击可取消选择。默认菜单原有选择单独保留。任务期间扩展不能调用普通 `select` 绕过授权。
- 续局或 [Recover](extension-api-1.3.md) 时，扩展自行保存任务内容和当前选择。恢复后使用新会话和修订号重新授权。`selectable(choices, savedId)` 可以恢复列表内的选择，省略第二个参数则从未选择开始。历史句柄不可序列化。

## 平局

持有 `VICTORY` 的扩展可以调用 `api.control().finish(ctx, new Victory(MatchWinner.DRAW, "猎人击杀了队友"))`。原因须非空，直接面向玩家显示。平局走正常结算、事件与恢复点保留流程。任务判定和提交之间若有延迟，应继续使用判定时捕获的会话与修订号。

已有服务器可手动补充下列内置语言键。升级不会改写已有的外部语言文件。

| 键 | zh_cn | en_us |
| --- | --- | --- |
| `winner.draw` | `§e平局` | `§eDraw` |
| `game.result.draw-title` | `§e平局` | `§eDraw` |

## 独立定位

`api.locating()` 在主线程使用。提交查询需要有效的扩展注册，无需控制指南针，也不会切换玩家的追踪目标。

```java
var query = new LocationQuery(match.id(), origin, LocationQuery.NETHER_PORTAL, 512);
var submitted = api.locating().locate(owner, query);
if (submitted.successful()) {
    LocationTask task = submitted.value().orElseThrow();
    task.result().thenAccept(result -> {
        if (result.status() == LocateResult.Status.FOUND) {
            var point = result.position().orElseThrow();
            var distance = result.distanceFrom(origin).orElseThrow();
            var bounds = result.bounds();
        }
    });
}
```

- `origin` 是目标世界内的 `WorldPosition`，包含世界 UUID 和 XYZ。不会自动换算维度。半径为 1～16384 格，且不能超过本局搜索半径。原生目标支持 `core:nether_portal`、`core:village`、`core:nether_fortress`、`core:bastion_remnant`、`core:trial_chambers`。传送门按三维方块位置搜索，结构按水平半径筛选。`distanceFrom` 返回同世界三维距离。
- `trackingBounds(playerId)` 仅读取当前追踪目标已知的结构外框。独立查询通过 `result.bounds()` 返回可用的外框，最小坐标包含在内，最大坐标不包含在内。外框可能包含空地。缺少元数据时返回空值，不能推断该位置没有结构。
- 自定义目标的定位器可实现 `IndependentTrackingLocator`，通过 `locateIndependent(query, cancellation)` 处理无玩家上下文的请求。提供器可用 `LocateResult.found(point, source, bounds)` 返回同世界外框。
- 请求提交失败时检查 `status()` 和 `message()`。已受理请求区分找到、未找到、执行失败。最多保留 64 项，每 tick 新启动至多 1 项，并行至多 8 项，含排队在内 10 秒超时。原生结构查询仍在主线程分步执行，传送门和扩展复用现有队列与缓存。切勿在服务器线程阻塞等待。
- 主线程调用 `task.close()` 只取消自己的订阅。会话结束、世界卸载、相关失效或所有者关闭也可取消，取消时异步结果异常完成。使用 `whenComplete` 处理取消和清理。结果处理若需写入 API，请调度到后续主线程 tick 并核对会话与任务版本。

## 玩家位置与传送门通行记录

`api.locating().history(playerId)` 返回当前运行对局参赛者的不可变历史快照，支持离线玩家，不读取离线玩家文件。每个世界只保留最近一次位置，按访问顺序排列。

| 方法 | 返回内容 |
| --- | --- |
| `latest()` | 最后已知位置 |
| `lastIn(worldId)` | 指定世界的最后已知位置 |
| `lastPassageFrom(worldId)` | 最近一次从该世界出发的下界门通行 |
| `passages()` | 按时间从早到晚排列的最近 32 次成功通行 |

`PortalPassage` 含入口位置 `entrance()`、实际到达位置 `exit()` 和时间 `at()`。只记录主世界与下界之间经下界门完成的跨世界移动，不将搜索坐标、取消的传送或命令传送记为出口。记录随普通续局和 Recover 快照保存。旧快照缺少通行字段时按空列表读取。

## 兼容性

新增能力为 `SELECTABLE_TRACKING`、`DRAW`、`READ_ONLY_LOCATING`、`POSITION_HISTORY`、`PORTAL_HISTORY`。同时支持旧服务端时，先按名称检查能力再加载依赖新类型的代码。`TrackingOverrideRequest`、`TrackingControlSnapshot` 和 `LocateResult` 保留了 1.3 的构造方法。对 `TrackingOverrideMode` 或 `MatchWinner` 做穷举分支的扩展需要处理新增枚举值。
