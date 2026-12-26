# 恢复点存储

`RecoveryStore(Path dir)` 只记录专用目录。所有操作由同一个 I/O 工作线程串行调用，可能抛出 `IOException`。同一目录仅供一个写入者使用。

## 数据读写

- `begin(UUID match)` 清空上一局的索引并建立新局。正常续局用原 UUID 重新建立基线。空闲时可以先用 `resetStage()` 准备基线，再在正式开局时用 `beginPrepared(UUID match)` 保留这些暂存对象。
- `stage(Map<String,byte[]> changes, Set<String> deletes)` 和 `stageSources(Map<String,RecoveryStore.Source>, Set<String>)` 在同一个存储实例中分批暂存基线，逐项压缩到磁盘，仅在内存保留索引。随后调用 `commit` 或 `commitSources` 合入最后一批变更，再一次性发布完整快照。未提交的批次不能恢复，进程重启后应重新采集。新局及结束会丢弃未提交批次。
- `commit(UUID match, Instant at, Map<String,byte[]> changed, Set<String> deleted)` 应用变更和删除。首次提交应提供完整基线。提交时间按采集时间递增。
- `finish(UUID match, Instant cutoff)` 在最近五份完整索引中，从新到旧选择结束前 15 秒内校验成功的一份。结束后通过 `Optional<RecoveryStore.Point> available()` 读取 UUID 和采集时间（`match()`、`at()`）。15 秒按结束时间计算，重启不重新计时。
- `Map<String,byte[]> load()` 读取已选定的恢复点。`safety(Map<String,byte[]> full)` 在应用恢复之前建立完整安全副本。`interrupted()` 表示安全副本尚未清除，重启后也能检测。回滚可用 `loadSafety()`。仅在恢复或回滚全部成功后调用 `clearSafety()`。安全副本存在时禁止再次写入快照或启动新局。
- 大文件使用 `commitSources(UUID, Instant, Map<String,RecoveryStore.Source>, Set<String>)` 和 `safetySources(Map<String,RecoveryStore.Source>)`。每个 `Source.open()` 提供一个 `InputStream`，由存储层关闭，例如 `() -> Files.newInputStream(path)`。调用方须保证读取期间源文件稳定。
- 逐项恢复用 `Set<String> keys()`、`byte[] load(String key)`、`copyTo(String key, OutputStream out)`。安全副本对应 `safetyKeys()`、`loadSafety(String key)` 和 `copySafetyTo(String key, OutputStream out)`。可先用 `verify()` 或 `verifySafety()` 完整预检。输出流由调用方关闭，流式写入时应先写临时文件，校验通过后再替换目标。键是逻辑标识，调用方应根据允许列表映射路径。

## 磁盘格式与故障处理

完整索引和独立对象使用未压缩内容的 SHA-256 定位，按 zlib 格式保存为 `objects/<hash>.z`。从 1.1.3 起，世界基线采用分批写入。每个区域文件内复用读取句柄，读取每条记录后复查扇区偏移。每批达到 128 条或累计原始数据达到 8 MiB 时写出，单条不拆分。每个新对象独立压缩，一批压缩流合并保存为 `objects/<整包 SHA-256>.pack`，每包只需一次文件刷盘和原子替换。索引记录每项的原始 SHA-256、长度和在包中的位置。读取时只解压指定范围，校验原始长度和内容摘要。首份快照将已加载的区块也分批写入私有基线，再合并删除项和其余数据，最后原子提交。后续增量继续使用独立对象。包中最后一个引用消失后才可回收整个文件。

1.1.3 仍可读取旧版单对象索引。含打包条目的新索引使用格式 2，旧版不能读取。需要降级时请先处理完新恢复点并备份存档与恢复目录。每份索引按逻辑键排序，记录对象摘要和原始长度，可独立读取。删除键会从下一份索引移除，旧版本仍能读取。两次提交内容完全相同时只新增时间记录。

`catalog` 包含格式版本、对局、历史或已选定的索引、安全副本指针和校验和。先写入并强制刷出对象，再以同目录临时文件原子替换该文件。文件系统不支持原子替换时拒绝提交。平台支持时也刷出目录项。保存成功后才回收过期对象，包含暂存数据在内的所有引用均保留。扫描不会递归进入其他目录，也不会跟随对象链接。`bytes()` 统计目录中受管理文件的实际字节长度，包括尚未回收的对象和对象临时文件，未计文件系统分配开销。

单个键限 4096 个 UTF-8 字节，单对象限 256 MiB，每份完整索引限 20 万项、32 MiB 和 1 TiB 逻辑数据。`load()` 和 `loadSafety()` 合计原始大小各限 512 MiB，更大的快照应逐项读取。读取时检查长度、压缩结束位置、SHA-256 和索引格式。选定时仅考虑 `[cutoff - 15s, cutoff)` 内的候选，损坏时按时间回退。已选定后 `available()` 只查询元数据，恢复必须再次校验对象，校验失败即中止。

校验和异常、格式不兼容，或原对象目录仍在但 `catalog` 缺失时，拒绝自动覆盖。处理前请停服并备份整个专用目录，保留安全副本和世界数据。原子发布的范围仅限本存储，世界写回和扩展状态的一致性还取决于调用方的事务处理。磁盘故障、断电和直接修改存储文件仍可能造成数据丢失。
