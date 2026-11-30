package o.lartifa.jam.llm

import cc.moecraft.logger.HyLogger
import com.sksamuel.scrimage.ImmutableImage
import o.lartifa.jam.pool.JamContext

import java.util.Base64
import scala.util.matching.Regex
import scala.util.{Failure, Try}

/**
 * 从本条消息抽出可送给 vision 的图：CQ:image → 下载 → 体积/边长超限则跳过。
 */
object ChatCurrentImages {

  final case class VisionImage(dataUrl: String, mime: String, bytes: Int, side: Int)

  // 兼容 file/url 顺序不定：[CQ:image,file=...,url=...] 或 [CQ:image,url=...,file=...]
  private val CqImage: Regex = """\[CQ:image([^\]]*)]""".r
  private val UrlParam: Regex = """(?:^|,)url=([^,\]]+)""".r
  private val FileParam: Regex = """(?:^|,)file=([^,\]]+)""".r

  private lazy val logger: HyLogger =
    JamContext.loggerFactory.get().getLogger(ChatCurrentImages.getClass)

  /**
   * @param message  本条消息原文
   * @param maxBytes 单图体积上限（字节）；0=不限
   * @param maxSide  长边像素上限；0=不限
   * @param maxCount 最多带几张；超出截断
   */
  def extract(
    message: String,
    maxBytes: Int,
    maxSide: Int,
    maxCount: Int,
  ): List[VisionImage] = {
    if (message == null || message.isEmpty || maxCount <= 0) Nil
    else {
      val urls = CqImage
        .findAllMatchIn(message.replaceAll("""\s""", ""))
        .flatMap { m =>
          val body = m.group(1)
          UrlParam.findFirstMatchIn(body).map(_.group(1).trim).filter(_.nonEmpty).orElse {
            FileParam
              .findFirstMatchIn(body)
              .map(_.group(1).trim)
              .filter(f => f.startsWith("http://") || f.startsWith("https://"))
          }
        }
        .toList
        .distinct
      urls.iterator
        .flatMap(url => downloadAsVision(url, maxBytes, maxSide))
        .take(maxCount)
        .toList
    }
  }

  /** 本条是否含 CQ 图片段（不下载） */
  def containsCqImage(message: String): Boolean =
    message != null && CqImage.findFirstIn(message.replaceAll("""\s""", "")).isDefined

  /** 文案里的 CQ 图换成「[图片]」，避免模型读到原始 CQ */
  def redactCqImages(message: String): String =
    if (message == null || message.isEmpty) ""
    else CqImage.replaceAllIn(message, "[图片]").trim

  private def downloadAsVision(url: String, maxBytes: Int, maxSide: Int): Option[VisionImage] = {
    val resp = Try(requests.get(url, readTimeout = 15000, connectTimeout = 8000)).recoverWith { err =>
      logger.warning(s"看图下载失败：$url — ${err.getMessage}")
      Failure(err)
    }.getOrElse(return None)
    if (resp.statusCode < 200 || resp.statusCode >= 300) {
      logger.warning(s"看图下载 HTTP ${resp.statusCode}：$url")
      return None
    }
    val bytes = resp.bytes
    if (bytes == null || bytes.isEmpty) return None
    if (maxBytes > 0 && bytes.length > maxBytes) {
      logger.debug(s"看图跳过（体积 ${bytes.length} > $maxBytes）：$url")
      return None
    }
    val mime = detectMime(resp.contentType, bytes)
    if (mime.isEmpty) {
      logger.debug(s"看图跳过（格式不支持）：$url")
      return None
    }
    val side = Try {
      val img = ImmutableImage.loader().fromBytes(bytes)
      math.max(img.width, img.height)
    }.getOrElse(-1)
    if (side < 0) {
      logger.debug(s"看图跳过（无法解码尺寸）：$url")
      return None
    }
    if (maxSide > 0 && side > maxSide) {
      logger.debug(s"看图跳过（边长 $side > $maxSide）：$url")
      return None
    }
    val b64 = Base64.getEncoder.encodeToString(bytes)
    Some(VisionImage(s"data:$mime;base64,$b64", mime, bytes.length, side))
  }

  private[llm] def detectMime(contentType: Option[String], bytes: Array[Byte]): String = {
    contentType
      .map(_.toLowerCase)
      .collect {
        case ct if ct.contains("jpeg") || ct.contains("jpg") => "image/jpeg"
        case ct if ct.contains("png")                        => "image/png"
        case ct if ct.contains("gif")                        => "image/gif"
        case ct if ct.contains("webp")                       => "image/webp"
      }
      .getOrElse(sniffMime(bytes))
  }

  private def sniffMime(bytes: Array[Byte]): String = {
    if (bytes.length >= 3 && (bytes(0) & 0xff) == 0xff && (bytes(1) & 0xff) == 0xd8) "image/jpeg"
    else if (
      bytes.length >= 8 &&
      bytes(0) == 0x89.toByte && bytes(1) == 0x50 && bytes(2) == 0x4e && bytes(3) == 0x47
    ) "image/png"
    else if (
      bytes.length >= 6 &&
      bytes(0) == 'G' && bytes(1) == 'I' && bytes(2) == 'F'
    ) "image/gif"
    else if (
      bytes.length >= 12 &&
      bytes(0) == 'R' && bytes(1) == 'I' && bytes(2) == 'F' && bytes(3) == 'F' &&
      bytes(8) == 'W' && bytes(9) == 'E' && bytes(10) == 'B' && bytes(11) == 'P'
    ) "image/webp"
    else ""
  }
}
