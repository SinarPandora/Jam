package o.lartifa.jam.llm

import com.sksamuel.scrimage.ImmutableImage
import o.lartifa.jam.onebot.cq.Cq
import o.lartifa.jam.pool.JamContext
import zio.ZIO

import java.util.Base64
import scala.collection.mutable
import scala.util.matching.Regex
import scala.util.{Failure, Try}

/**
 * 从消息里抽出可送给 vision 的图：CQ:image → 下载 → 超体积/边长则用 MozJPEG 压到预算内。
 * 最近几条历史里的图也算，不只有当前这一句。
 * 表情 / 动画表情（sub_type≠0 或 summary 含「动画表情」）不送看图，只留正常发的图。
 * CQ 里已有 file_size 且超过「下载硬顶」的，不下载；超过送给模型的体积上限仍会下载再压。
 * `summary=[动画表情]` 解码后括号里还有 `]`，不能用「遇到第一个 ] 就截断」。
 */
object ChatCurrentImages {

  final case class VisionImage(
    dataUrl: String,
    mime: String,
    bytes: Int,
    side: Int,
    speaker: String = "",
    slotIndex: Int = 0,
  )

  /** 对话文本里已编号的非表情图片占位，先于下载存在。 */
  final case class PhotoSlot(
    index: Int,
    speaker: String,
    url: Option[String],
    fileSize: Option[Long],
    messageId: Long = 0L,
    senderId: Long = 0L,
    isCurrent: Boolean = false,
    isQuoted: Boolean = false,
  )

  /** 一条待下载的图。fileSize 来自 CQ 的 file_size，没有就是 None；speaker 为空表示无归属。 */
  private[llm] final case class ImageRef(url: String, fileSize: Option[Long], speaker: String = "")

  /** 默认下载硬顶 20MiB，防止巨图拖垮闲聊线程。 */
  val DefaultDownloadMaxBytes: Int = 20 * 1024 * 1024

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

  /**
   * @param message           本条消息原文
   * @param maxBytes          送给模型的单图体积上限（字节）；0=不限；超了用 MozJPEG 压
   * @param maxSide           长边像素上限；0=不限；超了先缩边再压
   * @param maxCount          最多带几张；超出截断
   * @param downloadMaxBytes  下载硬顶（字节）；0=不限；CQ 已写明更大则不下载
   * @param mozJpegPath       MozJPEG `cjpeg` 路径；空则自动查找
   */
  def extract(
    message: String,
    maxBytes: Int,
    maxSide: Int,
    maxCount: Int,
    downloadMaxBytes: Int = DefaultDownloadMaxBytes,
    mozJpegPath: String = "",
  ): List[VisionImage] =
    extractAll(List(message), maxBytes, maxSide, maxCount, downloadMaxBytes, mozJpegPath)

  /**
   * 按给出的顺序抽图。前面的优先（通常是当前这句，然后是更新的历史）。
   * 同一链接只下一次，满 maxCount 就停。
   */
  def extractAll(
    messages: Seq[String],
    maxBytes: Int,
    maxSide: Int,
    maxCount: Int,
    downloadMaxBytes: Int = DefaultDownloadMaxBytes,
    mozJpegPath: String = "",
  ): List[VisionImage] =
    extractAllAttributed(
      messages.map("" -> _),
      maxBytes,
      maxSide,
      maxCount,
      downloadMaxBytes,
      mozJpegPath,
      requireSpeaker = false,
    )

  /**
   * 带说话人抽图：每条 `(说话人, 正文)`；无说话人的图默认不送（避免裸图）。
   * 顺序仍是前面优先，表情不进队列。
   */
  def extractAllAttributed(
    messages: Seq[(String, String)],
    maxBytes: Int,
    maxSide: Int,
    maxCount: Int,
    downloadMaxBytes: Int = DefaultDownloadMaxBytes,
    mozJpegPath: String = "",
    requireSpeaker: Boolean = true,
  ): List[VisionImage] = {
    if (maxCount <= 0) Nil
    else {
      val cjpeg = VisionMozJpeg.resolveCjpeg(mozJpegPath)
      orderedImagesAttributed(messages).iterator
        .filter(ref => !requireSpeaker || ref.speaker.trim.nonEmpty)
        .filter(ref => acceptsDownloadSize(ref.fileSize, downloadMaxBytes))
        .flatMap { ref =>
          downloadAsVision(ref.url, maxBytes, maxSide, downloadMaxBytes, cjpeg).map(
            _.copy(speaker = ref.speaker.trim),
          )
        }
        .take(maxCount)
        .toList
    }
  }

  /**
   * 按已选中的对话编号槽位下载看图，保留原对话序号 `slotIndex` 与发送人 `speaker`。
   * 同一 url 只下一次，满 maxCount 就停。
   */
  def extractSlots(
    slots: Seq[PhotoSlot],
    maxBytes: Int,
    maxSide: Int,
    maxCount: Int,
    downloadMaxBytes: Int = DefaultDownloadMaxBytes,
    mozJpegPath: String = "",
    requireSpeaker: Boolean = true,
  ): List[VisionImage] = {
    if (maxCount <= 0 || slots.isEmpty) Nil
    else {
      val cjpeg = VisionMozJpeg.resolveCjpeg(mozJpegPath)
      val seen = mutable.LinkedHashSet.empty[String]
      slots.iterator
        .filter(slot => !requireSpeaker || slot.speaker.trim.nonEmpty)
        .filter(slot => acceptsDownloadSize(slot.fileSize, downloadMaxBytes))
        .flatMap { slot =>
          slot.url.map(_.trim).filter(u => u.nonEmpty && seen.add(u)).flatMap { url =>
            downloadAsVision(url, maxBytes, maxSide, downloadMaxBytes, cjpeg).map(
              _.copy(speaker = slot.speaker.trim, slotIndex = slot.index),
            )
          }
        }
        .take(maxCount)
        .toList
    }
  }

  /** 多条消息里的图链，前面的优先，重复链接只留第一次 */
  private[llm] def orderedImageUrls(messages: Seq[String]): List[String] =
    orderedImages(messages).map(_.url)

  /** 带上 CQ 里的 file_size。同一链接只留第一次出现的大小。表情图不进看图队列。 */
  private[llm] def orderedImages(messages: Seq[String]): List[ImageRef] =
    orderedImagesAttributed(messages.map("" -> _))

  /**
   * 带说话人抽链接：同一 url 只留第一次；表情不进队列。
   * speaker 空串表示这条没有归属。
   */
  private[llm] def orderedImagesAttributed(messages: Seq[(String, String)]): List[ImageRef] = {
    val seen = mutable.LinkedHashSet.empty[String]
    val out = List.newBuilder[ImageRef]
    messages.foreach { case (speaker, message) =>
      val who = Option(speaker).map(_.trim).getOrElse("")
      tags(message).foreach { tag =>
        if (!tag.sticker) {
          tag.url.foreach { url =>
            if (seen.add(url)) out += ImageRef(url, tag.fileSize, who)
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
   * CQ 已经写了大小、并且超过「下载硬顶」时，直接不下载。
   * 没写大小，或硬顶是 0，先放行；下载后再按真实字节挡。
   * 送给模型的体积上限（max_bytes）不再挡下载，超了会压。
   */
  private[llm] def acceptsDownloadSize(fileSize: Option[Long], downloadMaxBytes: Int): Boolean =
    downloadMaxBytes <= 0 || fileSize.forall(size => size >= 0 && size <= downloadMaxBytes.toLong)

  /** @deprecated 语义已拆成「下载硬顶」；保留别名给旧测试过渡 */
  private[llm] def acceptsReportedSize(fileSize: Option[Long], maxBytes: Int): Boolean =
    acceptsDownloadSize(fileSize, maxBytes)

  /** 按出现顺序抽出图片链接。没有 url 时，file 本身是 http(s) 也算。 */
  private[llm] def imageUrls(message: String): List[String] =
    tags(message).flatMap(_.url).distinct

  /** 本条是否含 CQ 图片段（不下载） */
  def containsCqImage(message: String): Boolean =
    message != null && message.contains(Tag)

  /** 本条是否含普通图（排除动画表情/sticker；不下载） */
  def containsNormalPhoto(message: String): Boolean =
    message != null && message.contains(Tag) && tags(message).exists(t => !t.sticker)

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

  private val QuoteLinePattern: Regex = """^\[引用\]([^：\n]+)：(.*)$""".r

  /**
   * 展开后的消息可能带 `[引用]原发送人：…` 前缀行。
   * 引用行里的图片归原发送人（`isQuoted = true, isCurrent = false`），其余行归本条说话人 `speaker`。
   */
  def redactExpandedAttributed(
    message: String,
    speaker: String,
    startIndex: Int,
    messageId: Long = 0L,
    senderId: Long = 0L,
    isCurrent: Boolean = false,
    singleLine: Boolean = false,
  ): (String, List[PhotoSlot]) = {
    if (message == null || message.isEmpty) ("", Nil)
    else {
      val sep = if (singleLine) " " else "\n"
      val rawLines = message.split('\n')
      val sb = new StringBuilder
      val slots = List.newBuilder[PhotoSlot]
      var nextIdx = math.max(1, startIndex)
      var i = 0
      while (i < rawLines.length) {
        val line = rawLines(i)
        val (lineShown, lineSlots) = line match {
          case QuoteLinePattern(quotedWho, body) =>
            val qWho = quotedWho.trim
            val (redactedBody, bodySlots) = redactCqImagesAttributed(
              body,
              speaker = qWho,
              startIndex = nextIdx,
              messageId = messageId,
              senderId = -1L,
              isCurrent = false,
              isQuoted = true,
            )
            (s"[引用]$qWho：$redactedBody", bodySlots)
          case _ =>
            redactCqImagesAttributed(
              line,
              speaker = speaker,
              startIndex = nextIdx,
              messageId = messageId,
              senderId = senderId,
              isCurrent = isCurrent,
              isQuoted = false,
            )
        }
        if (i > 0) sb.append(sep)
        sb.append(lineShown)
        nextIdx += lineSlots.size
        slots ++= lineSlots
        i += 1
      }
      (sb.result().trim, slots.result())
    }
  }

  /**
   * 按对话顺序把普通图替换为带序号与发送人的占位 `[图片#1（张三发的）]`，
   * 表情仍替换为 `[表情]`，同时返回所有普通图槽位（即使没 url 也会保留编号，便于与下载解耦）。
   */
  def redactCqImagesAttributed(
    message: String,
    speaker: String,
    startIndex: Int,
    messageId: Long = 0L,
    senderId: Long = 0L,
    isCurrent: Boolean = false,
    isQuoted: Boolean = false,
  ): (String, List[PhotoSlot]) = {
    val who = Option(speaker).map(_.trim).getOrElse("")
    if (message == null || message.isEmpty) ("", Nil)
    else {
      val found = tags(message)
      if (found.isEmpty) (message.trim, Nil)
      else {
        val sb = new StringBuilder
        val slots = List.newBuilder[PhotoSlot]
        var cursor = 0
        var nextIdx = math.max(1, startIndex)
        found.foreach { tag =>
          if (tag.start >= cursor) {
            sb.append(message.substring(cursor, tag.start))
            if (tag.sticker) {
              sb.append("[表情]")
            } else {
              val idx = nextIdx
              nextIdx += 1
              val tagLabel =
                if (who.nonEmpty) s"[图片#${idx}（${who}发的）]"
                else s"[图片#${idx}]"
              sb.append(tagLabel)
              slots += PhotoSlot(
                index = idx,
                speaker = who,
                url = tag.url,
                fileSize = tag.fileSize,
                messageId = messageId,
                senderId = senderId,
                isCurrent = isCurrent,
                isQuoted = isQuoted,
              )
            }
            cursor = tag.end
          }
        }
        if (cursor < message.length) sb.append(message.substring(cursor))
        (sb.result().trim, slots.result())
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
        val closeRel = findTagClose(rest)
        val searchSlice = if (closeRel >= 0) rest.substring(0, closeRel) else rest
        NextKey.findFirstMatchIn(searchSlice) match {
          case Some(hit) =>
            params.put(key, Cq.decodeMessage(searchSlice.substring(0, hit.start).trim))
            i = valueStart + hit.start + 1
          case None =>
            val endRel = if (closeRel >= 0) closeRel else rest.indexOf(']')
            if (endRel < 0) return None
            params.put(key, Cq.decodeMessage(rest.substring(0, endRel).trim))
            closed = valueStart + endRel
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

  private def findTagClose(s: String): Int = {
    var depth = 0
    var i = 0
    while (i < s.length) {
      val c = s.charAt(i)
      if (c == '[') depth += 1
      else if (c == ']') {
        if (depth == 0) return i
        depth -= 1
      }
      i += 1
    }
    -1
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

  private def downloadAsVision(
    url: String,
    maxBytes: Int,
    maxSide: Int,
    downloadMaxBytes: Int,
    cjpeg: Option[String],
  ): Option[VisionImage] = {
    val resp = Try(requests.get(url, readTimeout = 15000, connectTimeout = 8000)).recoverWith { err =>
      JamContext.runZIO(ZIO.logWarning(s"看图下载失败：$url — ${err.getMessage}"))
      Failure(err)
    }.getOrElse(return None)
    if (resp.statusCode < 200 || resp.statusCode >= 300) {
      JamContext.runZIO(ZIO.logWarning(s"看图下载 HTTP ${resp.statusCode}：$url"))
      return None
    }
    val bytes = resp.bytes
    if (bytes == null || bytes.isEmpty) return None
    if (downloadMaxBytes > 0 && bytes.length > downloadMaxBytes) {
      JamContext.runZIO(
        ZIO.logDebug(s"看图跳过（下载体积 ${bytes.length} > 硬顶 $downloadMaxBytes）：$url"),
      )
      return None
    }
    val mime = detectMime(resp.contentType, bytes)
    if (mime.isEmpty) {
      JamContext.runZIO(ZIO.logDebug(s"看图跳过（格式不支持）：$url"))
      return None
    }
    val img = Try(ImmutableImage.loader().fromBytes(bytes)).getOrElse {
      JamContext.runZIO(ZIO.logDebug(s"看图跳过（无法解码）：$url"))
      return None
    }
    val side = math.max(img.width, img.height)
    val withinBytes = maxBytes <= 0 || bytes.length <= maxBytes
    val withinSide = maxSide <= 0 || side <= maxSide
    if (withinBytes && withinSide) {
      val b64 = Base64.getEncoder.encodeToString(bytes)
      return Some(VisionImage(s"data:$mime;base64,$b64", mime, bytes.length, side))
    }
    val encoder = cjpeg.getOrElse {
      JamContext.runZIO(
        ZIO.logWarning(
          s"看图需压缩但未找到 MozJPEG cjpeg（体积=${bytes.length}, 边长=$side），已跳过：$url",
        ),
      )
      return None
    }
    VisionMozJpeg.compressToBudget(img, maxBytes, maxSide, encoder) match {
      case None =>
        JamContext.runZIO(
          ZIO.logDebug(s"看图跳过（MozJPEG 仍压不进预算 maxBytes=$maxBytes maxSide=$maxSide）：$url"),
        )
        None
      case Some(compressed) =>
        val outSide = Try {
          val out = ImmutableImage.loader().fromBytes(compressed)
          math.max(out.width, out.height)
        }.getOrElse(side)
        JamContext.runZIO(
          ZIO.logDebug(
            s"看图已压：${bytes.length}→${compressed.length} bytes，边长 $side→$outSide：$url",
          ),
        )
        val b64 = Base64.getEncoder.encodeToString(compressed)
        Some(VisionImage(s"data:image/jpeg;base64,$b64", "image/jpeg", compressed.length, outSide))
    }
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
