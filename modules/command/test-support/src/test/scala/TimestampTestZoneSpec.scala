package io.github.j5ik2o.pcqrses.command.test

import java.time.ZoneId
import org.scalatest.funsuite.AnyFunSuite

class TimestampTestZoneSpec extends AnyFunSuite {
  test("the forked timestamp test JVM runs in America/New_York") {
    assert(ZoneId.systemDefault().getId == "America/New_York")
  }
}
