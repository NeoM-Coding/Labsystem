# 业务结果与故障契约

RpcResult 的成功数据与失败 RpcError 互斥。Void 成功允许 data=null，不使用 Optional 是否有值判断成功。dataOption/errorOption 仅供 Java 解包，RPC 不传输 Optional。map 只处理成功，fold 必须显式处理两条分支；转换函数自身抛出的异常继续传播，不伪装成业务失败。

预期拒绝使用 RpcResult.rejected(ErrorCode)，仅接受 4xx 业务码。权限不足、未登录在返回 RpcResult 的授权入口直接返回 403/401，业务方法不执行。新增代码中的参数、资源不存在、状态冲突应在写入前返回结果。

数据库驱动的 DuplicateKeyException、约束和并发冲突在边界映射为业务失败；事务内部不提前吞掉驱动异常，以保留回滚。未知异常、依赖不可用、超时保持真正故障。历史 BusinessException 在 RPC 边界兼容转换；不要求一夜间删除所有抛出点，也不能把写入后的异常机械改成 return。

Web 使用 RpcClient.outcome + DiyResponseEntity.fromRpc，保留 HTTP 状态和 code/ok/msg/data/traceId。所有 HTTP 控制器已迁移。文件下载成功返回文件，失败返回同一 JSON 错误契约；登录只在成功分支创建会话。旧 RpcClient.call/require 留给必须中断内部流程的兼容调用，不能用作新 Web 业务失败通道。

前端以 HTTP 状态区分业务拒绝与系统故障：4xx 为橙色“操作未完成”，5xx 为红色“服务暂时异常”；网络、超时单独归类，401 继续现有会话处理，local/global/silent 策略及消息去重保持不变。追踪编号用于排障，不显示原始服务器堆栈。成功 HTTP 状态承载失败的旧适配器仍由 ok=false 检出；正式接口必须返回准确的 HTTP 状态。

业务失败不设置 ERROR span，不记录异常事件；真正故障保留异常栈和 ERROR。审计跳过失败结果。安全拒绝仍可保留低级别诊断日志，不能因为不属于系统故障而放行操作。

验证覆盖结果映射、403 HTTP 契约、失败不执行成功分支、权限拒绝不进入方法、失败不写成功审计、真实异常触发事务回滚，以及前端通知分类。
