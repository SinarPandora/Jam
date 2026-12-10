package o.lartifa.jam.database

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Locale
import java.util.regex.Pattern
import scala.jdk.CollectionConverters.*

/**
 * 对照 Flyway 迁移和业务代码，找出「建了表但没人用、又没删」的情况。
 *
 * 代码引用只认仓库里的 scala / conf / ssdl / sxdl 文本（含 SQL 字面量和 Slick 表名字符串），
 * 并且按迁移里写下的小写表名做整词匹配。大小写不同，或包在更长的标识符里，都不算。
 * 迁移脚本自身、以及 [[RetiredTables]] 这份名单，都不算引用。
 */
object TableMigrationGuard {

  final case class TableProblem(table: String, detail: String) {
    override def toString: String = s"$table：$detail"
  }

  object TableProblem {
    val Unreferenced: String = "代码未引用，也没有列入退役名单"
    val RetiredNotDropped: String = "已列入退役名单，但没有被更晚的迁移删除"
    val RetiredStillReferenced: String = "已列入退役名单，但代码里仍有引用"
    val NeverCreated: String = "退役名单里有这张表，但迁移从未创建"
  }

  final case class TableLife(createdIn: Int, droppedIn: Option[Int])

  final case class SchemaHistory(tables: Map[String, TableLife]) {
    def stillPresent: Set[String] =
      tables.collect { case (name, life) if life.droppedIn.isEmpty => name }.toSet
  }

  final class CodeCorpus(text: String) {
    def references(table: String): Boolean = {
      val name = table.toLowerCase(Locale.ROOT)
      val pattern = Pattern.compile(
        "(?<![A-Za-z0-9_])" + Pattern.quote(name) + "(?![A-Za-z0-9_])"
      )
      pattern.matcher(text).find()
    }
  }

  private sealed trait SqlEvent
  private final case class Created(table: String) extends SqlEvent
  private final case class Dropped(table: String) extends SqlEvent

  private val versionedFile = Pattern.compile("(?i)^V(\\d+)__.+\\.sql$")
  private val createTable = Pattern.compile(
    """(?i)\bcreate\s+table\s+(?:if\s+not\s+exists\s+)?(?:[a-z_][a-z0-9_]*\.)?\"?([a-z_][a-z0-9_]*)\"?"""
  )
  private val dropTable = Pattern.compile(
    """(?i)\bdrop\s+table\s+(?:if\s+exists\s+)?(?:[a-z_][a-z0-9_]*\.)?\"?([a-z_][a-z0-9_]*)\"?"""
  )

  def repoRoot(): Path = {
    val start = Path.of(System.getProperty("user.dir")).toAbsolutePath.normalize()
    Iterator
      .iterate(Option(start))(_.flatMap(path => Option(path.getParent)))
      .takeWhile(_.nonEmpty)
      .map(_.get)
      .find { dir =>
        Files.isRegularFile(dir.resolve("build.sbt")) &&
        Files.isDirectory(dir.resolve("jam_self/src/main/resources/db/migration"))
      }
      .getOrElse {
        throw new IllegalStateException(
          s"从 $start 向上找不到仓库根（需要 build.sbt 和 jam_self 的迁移目录）"
        )
      }
  }

  def migrationFiles(root: Path): List[Path] = {
    val dir = root.resolve("jam_self/src/main/resources/db/migration")
    listFiles(dir).filter { path =>
      versionedFile.matcher(path.getFileName.toString).matches()
    }.sortBy { path =>
      val name = path.getFileName.toString
      (versionOf(name), name)
    }
  }

  def codeCorpus(root: Path): CodeCorpus = {
    val chunks = sourceFiles(root).map { path =>
      Files.readString(path, StandardCharsets.UTF_8)
    }
    new CodeCorpus(chunks.mkString("\n"))
  }

  def parse(files: Seq[Path]): SchemaHistory = {
    val tables = files.foldLeft(Map.empty[String, TableLife]) { (state, path) =>
      val version = versionOf(path.getFileName.toString)
      eventsIn(readSql(path)).foldLeft(state) { (inner, event) =>
        event match {
          case Created(table) =>
            inner.updated(table, TableLife(version, None))
          case Dropped(table) =>
            inner.get(table) match {
              case Some(life) if version > life.createdIn =>
                inner.updated(table, life.copy(droppedIn = Some(version)))
              case _ =>
                inner
            }
        }
      }
    }
    SchemaHistory(tables)
  }

  /** 某次删除迁移里 `drop table` 点名的表。 */
  def droppedTables(file: Path): Set[String] =
    eventsIn(readSql(file)).collect { case Dropped(table) => table }.toSet

  def problems(files: Seq[Path], corpus: CodeCorpus, retired: Set[String]): List[TableProblem] = {
    val history = parse(files)
    val created = history.tables.keySet
    val found = List.newBuilder[TableProblem]
    created.toList.sorted.foreach { table =>
      val referenced = corpus.references(table)
      val isRetired = retired.contains(table)
      val present = history.tables(table).droppedIn.isEmpty
      if (!referenced && !isRetired) {
        found += TableProblem(table, TableProblem.Unreferenced)
      }
      if (isRetired && present) {
        found += TableProblem(table, TableProblem.RetiredNotDropped)
      }
      if (isRetired && referenced) {
        found += TableProblem(table, TableProblem.RetiredStillReferenced)
      }
    }
    retired.toList.sorted.foreach { table =>
      if (!created.contains(table)) {
        found += TableProblem(table, TableProblem.NeverCreated)
      }
    }
    found.result()
  }

  private def versionOf(fileName: String): Int = {
    val matcher = versionedFile.matcher(fileName)
    if (!matcher.matches()) {
      throw new IllegalArgumentException(s"不是带版本号的迁移文件：$fileName")
    }
    matcher.group(1).toInt
  }

  private def readSql(path: Path): String =
    Files.readString(path, StandardCharsets.UTF_8).linesIterator.map(stripLineComment).mkString("\n")

  private def stripLineComment(line: String): String = {
    var inQuote = false
    var i = 0
    while (i < line.length) {
      val ch = line.charAt(i)
      if (ch == '\'') {
        inQuote = !inQuote
      } else if (!inQuote && ch == '-' && i + 1 < line.length && line.charAt(i + 1) == '-') {
        return line.substring(0, i)
      }
      i += 1
    }
    line
  }

  private def eventsIn(sql: String): List[SqlEvent] = {
    val found = scala.collection.mutable.ListBuffer.empty[(Int, SqlEvent)]
    def collect(pattern: Pattern, make: String => SqlEvent): Unit = {
      val matcher = pattern.matcher(sql)
      while (matcher.find()) {
        val raw = matcher.group(1)
        if (raw != null) {
          found += ((matcher.start(), make(raw.toLowerCase(Locale.ROOT))))
        }
      }
    }
    collect(createTable, Created.apply)
    collect(dropTable, Dropped.apply)
    found.sortBy(_._1).map(_._2).toList
  }

  private def sourceFiles(root: Path): List[Path] = {
    val skipDirs = Set("target", ".git", ".bsp", ".idea", "node_modules")
    val acc = List.newBuilder[Path]
    def walk(dir: Path): Unit = {
      val children = listFiles(dir)
      children.foreach { child =>
        val name = child.getFileName.toString
        if (Files.isDirectory(child)) {
          if (!skipDirs.contains(name)) walk(child)
        } else if (isSource(name)) {
          acc += child
        }
      }
    }
    walk(root)
    acc.result()
  }

  private def isSource(fileName: String): Boolean = {
    if (fileName == "RetiredTables.scala") false
    else {
      val dot = fileName.lastIndexOf('.')
      if (dot < 0) false
      else {
        val ext = fileName.substring(dot + 1)
        ext == "scala" || ext == "conf" || ext == "ssdl" || ext == "sxdl"
      }
    }
  }

  private def listFiles(dir: Path): List[Path] = {
    val stream = Files.list(dir)
    try stream.iterator().asScala.toList
    finally stream.close()
  }
}
