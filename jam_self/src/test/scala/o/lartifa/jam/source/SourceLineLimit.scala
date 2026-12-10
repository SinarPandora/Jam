package o.lartifa.jam.source

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/**
 * 检查 Scala 源文件的行数。
 *
 * 每个文件最多 [[MaxLines]] 行。已经更长的文件记在 [[SourceLineBaseline]]，
 * 只许变短或保持不变；变短之后要把基线改成现在的行数，避免再长回去。
 * 新文件超过上限就拆开，不要补进基线。
 *
 * `sbtn test` 会跑 [[SourceLineLimitSpec]]。main 和 test 都算。
 */
object SourceLineLimit {

  /** 单个 Scala 源文件允许的最大行数。超过这个数的现存文件见 [[SourceLineBaseline]]。 */
  val MaxLines: Int = 500

  final case class Violation(path: String, message: String) {
    override def toString: String = message
  }

  def render(found: List[Violation]): String = {
    val body = found.map(_.message).mkString("\n")
    s"""有 ${found.size} 个 Scala 文件违反行数规则：每个文件最多 $MaxLines 行；基线里的旧文件只许变短，变短后要把基线改小。
       |$body""".stripMargin
  }

  /**
   * 按人眼看到的行数计。最后一行即使没有换行符也算一行；空文件是 0 行。
   */
  def lineCount(text: String): Int =
    if (text.isEmpty) 0
    else {
      val newlines = text.count(_ == '\n')
      if (text.charAt(text.length - 1) == '\n') newlines else newlines + 1
    }

  def problems(
    measured: Map[String, Int],
    baseline: Map[String, Int],
    maxLines: Int = MaxLines,
  ): List[Violation] = {
    val paths = (measured.keySet ++ baseline.keySet).toList.sorted
    paths.flatMap { path =>
      (measured.get(path), baseline.get(path)) match {
        case (None, Some(_)) =>
          Some(Violation(path, s"基线里有 $path，仓库里已经没有这个文件。请删掉这条记录。"))
        case (Some(lines), Some(recorded)) if recorded <= maxLines =>
          val extra =
            if (lines > maxLines) s"它现在有 $lines 行，也超过上限。请拆开，不要留在基线里。"
            else "请删掉这条。"
          Some(Violation(
            path,
            s"$path 的基线是 $recorded 行，并没有超过 $maxLines 行上限。基线只登记已经超限的文件。$extra",
          ))
        case (Some(lines), Some(recorded)) if lines > recorded =>
          Some(Violation(
            path,
            s"$path 现在 $lines 行，基线是 $recorded 行。请把多出来的代码拆到别的文件。基线只能改小，不能改大。",
          ))
        case (Some(lines), Some(recorded)) if lines < recorded && lines > maxLines =>
          Some(Violation(
            path,
            s"$path 现在 $lines 行，基线还写着 $recorded 行。请把基线改成 $lines，这样它就不能再长回去。",
          ))
        case (Some(lines), Some(recorded)) if lines <= maxLines =>
          Some(Violation(
            path,
            s"$path 现在 $lines 行，已经不超过 $maxLines 行上限。请从基线里删掉它。",
          ))
        case (Some(lines), None) if lines > maxLines =>
          Some(Violation(
            path,
            s"$path 有 $lines 行，超过 $maxLines 行上限。请拆开。不要把它加进基线。",
          ))
        case _ =>
          None
      }
    }
  }

  def measure(root: Path = repoRoot()): Map[String, Int] =
    scalaSources(root).map { path =>
      val rel = root.relativize(path).toString.replace('\\', '/')
      rel -> lineCount(Files.readString(path))
    }.toMap

  def repoRoot(): Path = {
    val start = Path.of(System.getProperty("user.dir")).toAbsolutePath.normalize()
    Iterator.iterate(start)(_.getParent).takeWhile(_ != null).find { dir =>
      Files.isRegularFile(dir.resolve("build.sbt")) && Files.isDirectory(dir.resolve("jam_self"))
    }.getOrElse {
      throw new IllegalStateException(s"找不到仓库根目录，从 $start 往上没有同时包含 build.sbt 和 jam_self 的目录")
    }
  }

  private val SkipDirs: Set[String] = Set("target", ".git", ".bsp", ".idea", "node_modules")

  private def scalaSources(root: Path): List[Path] = {
    val acc = List.newBuilder[Path]
    def walk(dir: Path): Unit = {
      val stream = Files.list(dir)
      try {
        stream.iterator().asScala.foreach { child =>
          val name = child.getFileName.toString
          if (Files.isDirectory(child) && !Files.isSymbolicLink(child)) {
            if (!SkipDirs.contains(name)) walk(child)
          } else if (name.endsWith(".scala") && isSrcScala(root, child)) {
            acc += child
          }
        }
      } finally stream.close()
    }
    walk(root)
    acc.result().sortBy(_.toString)
  }

  private def isSrcScala(root: Path, path: Path): Boolean = {
    val rel = root.relativize(path).toString.replace('\\', '/')
    rel.contains("/src/main/scala/") || rel.contains("/src/test/scala/") ||
    rel.startsWith("src/main/scala/") || rel.startsWith("src/test/scala/")
  }
}
