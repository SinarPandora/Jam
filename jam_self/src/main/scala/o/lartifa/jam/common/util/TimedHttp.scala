package o.lartifa.jam.common.util

/**
 * 外网 GET 的默认超时。
 *
 * requests 里 `readTimeout` / `connectTimeout` 传 0 会一直等。
 * 数值与看图下载一致：读 15 秒，连接 8 秒。
 */
object TimedHttp {
  val ReadTimeoutMs: Int = 15000
  val ConnectTimeoutMs: Int = 8000

  def get(
    url: String,
    readTimeout: Int = ReadTimeoutMs,
    connectTimeout: Int = ConnectTimeoutMs,
    check: Boolean = true,
  ): requests.Response =
    requests.get(
      url,
      readTimeout = readTimeout,
      connectTimeout = connectTimeout,
      check = check,
    )
}
