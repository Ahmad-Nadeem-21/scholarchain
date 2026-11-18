package scholarchain.er

import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.er.io.ErIo

/** Hadoop output directories copied recursively from S3 hold non-data files; ER reads only parts.
  */
class DataFilesSpec extends AnyFunSuite:
  test("dataFiles skips _SUCCESS, .crc, hidden files and files under _/. directories") {
    val d = Files.createTempDirectory("er-datafiles")
    val sub = Files.createDirectories(d.resolve("family=a"))
    Files.writeString(d.resolve("part-r-00000"), "x\n")
    Files.writeString(sub.resolve("part-r-00001"), "x\n")
    Files.writeString(d.resolve("_SUCCESS"), "")
    Files.writeString(d.resolve(".part-r-00000.crc"), "crc")
    Files.writeString(d.resolve("part-r-00000.crc"), "crc")
    Files.writeString(d.resolve("_logs_x"), "x")
    val tmp = Files.createDirectories(d.resolve("_temporary").resolve("0"))
    Files.writeString(tmp.resolve("part-r-00002"), "x\n")
    val hid = Files.createDirectories(d.resolve(".staging"))
    Files.writeString(hid.resolve("part-r-00003"), "x\n")
    val got = ErIo.dataFiles(d).map(p => d.relativize(p).toString.replace('\\', '/'))
    assert(got == Vector("family=a/part-r-00001", "part-r-00000"))
  }
