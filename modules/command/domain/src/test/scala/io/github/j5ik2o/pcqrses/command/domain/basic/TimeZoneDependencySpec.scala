package io.github.j5ik2o.pcqrses.command.domain.basic

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import org.scalatest.funsuite.AnyFunSuite

class TimeZoneDependencySpec extends AnyFunSuite {
  test("T0' command and read-model sources require an explicit zone") {
    val root = Iterator
      .iterate(Path.of("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p => Files.isRegularFile(p.resolve("build.sbt")))
      .get
    val command = root.resolve("modules/command")
    val roots = Using.resource(Files.walk(command))(
      _.iterator.asScala.filter(_.endsWith("src/main")).toVector) :+
      root.resolve("apps/read-model-updater/src/main")
    val forbidden =
      """\b(LocalDateTime|ZoneId\s*\.\s*systemDefault|TimeZone\s*\.\s*getDefault|Clock\s*\.\s*systemDefaultZone)\b""".r
    val hits = for {
      source <- roots
      path <- Using.resource(Files.walk(source))(
        _.iterator.asScala.filter(_.toString.endsWith(".scala")).toVector)
      (line, index) <- Files.readAllLines(path).asScala.zipWithIndex
      if forbidden.findFirstIn(line).isDefined
    } yield s"${root.relativize(path)}:${index + 1} $line"
    assert(hits.isEmpty, hits.mkString("\n"))
  }
}
