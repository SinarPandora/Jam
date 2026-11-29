package o.lartifa.jam.ob.sender.returndata

/**
 * Lambda 兼容壳：旧 Picq `ReturnStatus.ok`（one_bot_legacy 已删）。
 * 与 [[o.lartifa.jam.onebot.protocol.api.QueryList.status]] 的 `"ok"` 字符串相等。
 */
object ReturnStatus {
  val ok: String = "ok"
}
