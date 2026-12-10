package o.lartifa.jam.sourcecheck

import java.nio.file.{Files, Path}
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters.*

/**
 * 把 AGENTS.md 里能靠文本判断的旧写法扫出来。
 * `sbt test` / `sbt testFull` 会跑 [[LessonScanSpec]]。
 */
object LessonScan {

  final case class Finding(path: String, line: Int, rule: String, detail: String) {
    def message: String =
      path + ":" + line.toString + " [" + rule + "] " + detail
  }

  def render(found: List[Finding]): String = {
    val body = found.map(_.message).mkString("\n")
    "发现 " + found.size.toString + " 处旧写法。\n" + body
  }

  def findingsIn(path: String, source: String): List[Finding] = {
    val norm = path.replace('\\', '/')
    val out = ListBuffer.empty[Finding]
    if (norm.endsWith(".scala")) {
      LessonScanWalk.walk(norm, source, 0, source.length, out)
      LessonScanRules.scanMaskedScala(norm, source, out)
      out ++= LessonScanRules.h2Findings(norm, source)
    } else if (norm.endsWith(".java")) {
      LessonScanRules.scanMaskedJava(norm, source, out)
    }
    if (norm == "build.sbt" || norm.endsWith("/build.sbt")) out ++= LessonScanRules.buildFindings(norm, source)
    if (norm.endsWith("/FlywayTasks.scala") || norm == "FlywayTasks.scala") out ++= LessonScanRules.flywayFindings(norm, source)
    if (norm.endsWith("/VisionMozJpeg.scala") || norm == "VisionMozJpeg.scala") out ++= LessonScanRules.mozjpegFindings(norm, source)
    out.toList
  }

  def scanRepo(root: Path = repoRoot()): List[Finding] = {
    val sources = sourceFiles(root).flatMap { p =>
      val rel = root.relativize(p).toString.replace('\\', '/')
      findingsIn(rel, Files.readString(p))
    }
    val build = root.resolve("build.sbt")
    val buildFound =
      if (Files.isRegularFile(build)) findingsIn("build.sbt", Files.readString(build))
      else Nil
    (sources ++ buildFound).sortBy(f => (f.path, f.line, f.rule))
  }

  def repoRoot(): Path = {
    val start = Path.of(System.getProperty("user.dir")).toAbsolutePath.normalize()
    Iterator.iterate(start)(_.getParent).takeWhile(_ != null).find { p =>
      Files.isRegularFile(p.resolve("build.sbt")) && Files.isDirectory(p.resolve("jam_self"))
    }.getOrElse {
      throw new IllegalStateException(s"找不到仓库根目录，从 $start 往上没有同时包含 build.sbt 和 jam_self 的目录")
    }
  }

  private def sourceFiles(root: Path): List[Path] = {
    val bases = List(
      root.resolve("jam_self"),
      root.resolve("jam_utils"),
      root.resolve("one_bot_runtime"),
      root.resolve("plugins"),
      root.resolve("project"),
    )
    bases.filter(Files.isDirectory(_)).flatMap { base =>
      Files.walk(base).iterator().asScala.filter { p =>
        if (!Files.isRegularFile(p)) false
        else {
          val rel = root.relativize(p).toString.replace('\\', '/')
          val name = p.getFileName.toString
          (name.endsWith(".scala") || name.endsWith(".java")) &&
            name != "Playground.scala" &&
            !rel.contains("/target/")
        }
      }.toList
    }
  }
}
