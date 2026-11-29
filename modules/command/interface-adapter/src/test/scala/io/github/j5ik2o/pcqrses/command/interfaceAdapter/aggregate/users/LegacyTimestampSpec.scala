package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import io.github.j5ik2o.pcqrses.command.domain.users.UserAccountEvent
import java.nio.file.Path
import java.time.ZoneId
import java.util.HexFormat
import scala.io.Source
import scala.util.{Try, Using}
import org.scalatest.funsuite.AnyFunSuite

class LegacyTimestampSpec extends AnyFunSuite {
  for (reader <- Seq("UTC", "Asia/Tokyo", "America/New_York", "Europe/London"))
    test(s"R4 $reader reads and rewrites all 864 legacy messages unchanged") {
      // A separate JVM keeps concurrent suites' default zones intact.
      val java = Path.of(sys.props("java.home"), "bin", "java").toString
      val process = new ProcessBuilder(
        java,
        s"-Duser.timezone=$reader",
        "-Djacoco-agent.destfile=" + sys.props.getOrElse(
          "jacoco-agent.destfile",
          "target/jacoco.exec"),
        "-cp",
        sys.props("java.class.path"),
        LegacyTimestampReader.getClass.getName.stripSuffix("$"),
        reader
      ).redirectErrorStream(true).start()
      val output = Using.resource(Source.fromInputStream(process.getInputStream))(_.mkString)
      assert(process.waitFor() == 0, output)
    }
}

object LegacyTimestampReader {
  def main(args: Array[String]): Unit = {
    require(ZoneId.systemDefault.getId == args(0))
    val events = new UserAccountEventSerializer
    val snapshots = new UserAccountSnapshotSerializer
    val failures = Vector.newBuilder[String]
    val shapes = Vector(
      "event-created",
      "event-renamed",
      "event-deleted",
      "snap-created-same",
      "snap-created-renamed",
      "snap-deleted")
    for (writer <- Seq(
        "UTC",
        "Asia/Tokyo",
        "America/New_York",
        "Europe/London",
        "Australia/Lord_Howe")) {
      val file = s"legacy-timestamps/old-write-${writer.replace('/', '_')}.tsv"
      val rows =
        Using.resource(Source.fromResource(file))(_.getLines().toVector.map(_.split("\t", -1)))
      require(rows.size == (if (writer == "UTC") 168 else 174), file)
      rows.grouped(6).foreach(group => require(group.map(_(3)) == shapes, file))
      rows.foreach { row =>
        require(row.length == 11 && row(0) == "row" && row(1) == writer, file)
        val kind = row(3)
        val bytes = HexFormat.of().parseHex(row(10))
        val expected = row(6).split(";").toVector.map { value =>
          val fields = value.split(":")
          (fields(0).toLong, fields(1).toInt)
        }
        val result = Try {
          val (times, rewritten) = if (kind.startsWith("event-")) {
            val event = events.fromBinary(bytes, "Envelope").asInstanceOf[UserAccountEvent]
            (Vector(event.occurredAt), events.toBinary(event))
          } else {
            val state =
              snapshots.fromBinary(bytes, if (kind == "snap-deleted") "Deleted" else "Created")
            val user = state match {
              case UserAccountAggregateState.Created(u) if kind != "snap-deleted" => u
              case UserAccountAggregateState.Deleted(u) if kind == "snap-deleted" => u
              case other => sys.error(s"Unexpected $other for $kind")
            }
            (Vector(user.createdAt, user.updatedAt), snapshots.toBinary(state))
          }
          val actual = times.map(_.toSecondsAndNanos)
          val identical = rewritten.sameElements(bytes)
          require(
            actual == expected && identical,
            s"expected=$expected actual=$actual identicalBytes=$identical")
        }
        result.failed.foreach(e => failures += s"$writer ${row(2)} $kind: $e")
      }
    }
    val failed = failures.result()
    require(
      failed.isEmpty,
      s"${failed.size}/864 failures in ${args(0)}\n${failed.take(12).mkString("\n")}")
  }
}
