package o.lartifa.jam.llm

import cc.moecraft.logger.HyLogger
import com.sksamuel.scrimage.ImmutableImage
import o.lartifa.jam.onebot.cq.Cq
import o.lartifa.jam.pool.JamContext

import java.util.Base64
import scala.collection.mutable
import scala.util.matching.Regex
import scala.util.{Failure, Try}

/**
 * 从消息里抽出可送给 vision 的图：CQ:image → 下载 → 体积/边长超限则跳过。
 * 最近几条历史里的图也算，不只有当前这一句。
 * 表情 / 动画表情（sub_type≠0 或 summary 含「动画表情」）不送看图，只留正常发的图。
 * CQ 里已有 file_size 且超过体积上限的，不下载。
 * `summary=[动画表情]` 解码后括号里还有 `]`，不能用「遇到第一个 ] 就截断」。
 */
object ChatCurrentImages {

  final case class VisionImage(dataUrl: String, mime: String, bytes: Int, side: Int)

  /** 一条待下载的图。fileSize 来自 CQ 的 file_size，没有就是 None。 */
  private[llm] final case class ImageRef(url: String, fileSize: Option[Long])

  private val Tag = "[CQ:image"
  // 下一个参数从逗号后的已知键开始，值里的 ] 或逗号不会被当成结束
  private val NextKey: Regex =
    """,\s*(file|url|sub_type|subtype|summary|file_size|type|id|cache)\s*=""".r

  private final case class CqImageTag(
    url: Option[String],
    fileSize: Option[Long],
    start: Int,
    end: Int,
    sticker: Boolean,
  )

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
  ): List[VisionImage] =
    extractAll(List(message), maxBytes, maxSide, maxCount)

  /**
   * 按给出的顺序抽图。前面的优先（通常是当前这句，然后是更新的历史）。
   * 同一链接只下一次，满 maxCount 就停。
   */
  def extractAll(
    messages: Seq[String],
    maxBytes: Int,
    maxSide: Int,
    maxCount: Int,
  ): List[VisionImage] = {
    if (maxCount <= 0) Nil
    else
      orderedImages(messages).iterator
        .filter(ref => acceptsReportedSize(ref.fileSize, maxBytes))
        .flatMap(ref => downloadAsVision(ref.url, maxBytes, maxSide))
        .take(maxCount)
        .toList
  }

  /** 多条消息里的图链，前面的优先，重复链接只留第一次 */
  private[llm] def orderedImageUrls(messages: Seq[String]): List[String] =
    orderedImages(messages).map(_.url)

  /** 带上 CQ 里的 file_size。同一链接只留第一次出现的大小。表情图不进看图队列。 */
  private[llm] def orderedImages(messages: Seq[String]): List[ImageRef] = {
    val seen = mutable.LinkedHashSet.empty[String]
    val out = List.newBuilder[ImageRef]
    messages.foreach { message =>
      tags(message).foreach { tag =>
        if (!tag.sticker) {
          tag.url.foreach { url =>
            if (seen.add(url)) out += ImageRef(url, tag.fileSize)
          }
        }
      }
    }
    out.result()
  }

  /**
   * NapCat / OneBot：sub_type=0 普通图；非 0（常见 1）表情包。
   * summary 含「动画表情」也当表情，避免漏标 sub_type 时仍送看图。
   */
  private[llm] def isStickerParams(params: mutable.Map[String, String]): Boolean = {
    val sub =
      params.get("sub_type").orElse(params.get("subtype")).map(_.trim).filter(_.nonEmpty)
    val summary = params.get("summary").map(_.trim).getOrElse("")
    sub.flatMap(_.toIntOption).exists(_ != 0) || summary.contains("动画表情")
  }

  /**
   * CQ 已经写了大小、并且超过上限时，直接不下载。
   * 没写大小，或上限是 0，先放行，下载后再按真实字节挡。
   */
  private[llm] def acceptsReportedSize(fileSize: Option[Long], maxBytes: Int): Boolean =
    maxBytes <= 0 || fileSize.forall(size => size >= 0 && size <= maxBytes.toLong)

  /** 按出现顺序抽出图片链接。没有 url 时，file 本身是 http(s) 也算。 */
  private[llm] def imageUrls(message: String): List[String] =
    tags(message).flatMap(_.url).distinct

  /** 本条是否含 CQ 图片段（不下载） */
  def containsCqImage(message: String): Boolean =
    message != null && message.contains(Tag)

  /** 文案里的 CQ 图换成「[图片]」/「[表情]」，避免模型读到原始 CQ */
  def redactCqImages(message: String): String = {
    if (message == null || message.isEmpty) ""
    else {
      val found = tags(message)
      if (found.isEmpty) message.trim
      else {
        val sb = new StringBuilder
        var cursor = 0
        found.foreach { tag =>
          if (tag.start >= cursor) {
            sb.append(message.substring(cursor, tag.start))
            sb.append(if (tag.sticker) "[表情]" else "[图片]")
            cursor = tag.end
          }
        }
        if (cursor < message.length) sb.append(message.substring(cursor))
        sb.result().trim
      }
    }
  }

  private def tags(message: String): List[CqImageTag] = {
    if (message == null || message.isEmpty) Nil
    else {
      val found = List.newBuilder[CqImageTag]
      var i = 0
      while (i < message.length) {
        val start = message.indexOf(Tag, i)
        if (start < 0) i = message.length
        else
          parseTag(message, start) match {
            case Some(tag) =>
              found += tag
              i = math.max(tag.end, start + Tag.length)
            case None =>
              i = start + Tag.length
          }
      }
      found.result()
    }
  }

  private def parseTag(message: String, start: Int): Option[CqImageTag] = {
    var i = start + Tag.length
    if (i >= message.length) None
    else if (message.charAt(i) == ']') Some(CqImageTag(None, None, start, i + 1, sticker = false))
    else if (message.charAt(i) != ',') None
    else {
      i += 1
      val params = mutable.LinkedHashMap.empty[String, String]
      var closed = -1
      var guard = 0
      while (guard < 32 && closed < 0 && i < message.length) {
        guard += 1
        while (i < message.length && message.charAt(i).isWhitespace) i += 1
        val eq = message.indexOf('=', i)
        if (eq < 0) return None
        val key = message.substring(i, eq).trim
        if (!key.matches("[A-Za-z0-9_]+")) return None
        val valueStart = eq + 1
        val rest = message.substring(valueStart)
        NextKey.findFirstMatchIn(rest) match {
          case Some(hit) =>
            params.put(key, Cq.decodeMessage(rest.substring(0, hit.start).trim))
            i = valueStart + hit.start + 1
          case None =>
            val closeRel = rest.indexOf(']')
            if (closeRel < 0) return None
            params.put(key, Cq.decodeMessage(rest.substring(0, closeRel).trim))
            closed = valueStart + closeRel
        }
      }
      if (closed < 0) None
      else
        Some(
          CqImageTag(
            pickUrl(params),
            fileSizeOf(params),
            start,
            closed + 1,
            sticker = isStickerParams(params),
          ),
        )
    }
  }

  private def fileSizeOf(params: mutable.Map[String, String]): Option[Long] =
    params.get("file_size").map(_.trim).filter(_.nonEmpty).flatMap(_.toLongOption)

  private def pickUrl(params: mutable.Map[String, String]): Option[String] =
    params.get("url").map(_.trim).filter(_.nonEmpty).orElse {
      params
        .get("file")
        .map(_.trim)
        .filter(file => file.startsWith("http://") || file.startsWith("https://"))
    }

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
