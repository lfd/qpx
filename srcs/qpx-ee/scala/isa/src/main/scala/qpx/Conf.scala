// SPDX-License-Identifier: GPL-2.0-only
// The reader of the TOML machine descriptions. A Conf carries its file and
// its dotted path, so every diagnostic names both.

package qpx

import java.nio.file.{Files, Paths}
import scala.collection.JavaConverters._
import scala.util.Try
import scala.util.control.NonFatal
import org.tomlj.{Toml, TomlArray, TomlTable}

class ConfigError(msg : String) extends Exception(msg)

case class Conf(table : TomlTable, where : String, path : String = "") {
  def fail(msg : String) : Nothing = Conf.fail(where, msg)

  def has(key : String) : Boolean = table.contains(one(key))
  def keys : Seq[String] = table.keySet.asScala.toSeq

  // How a key spells itself in a diagnostic.
  def at(key : String) : String = path + key

  // Fails on a key outside `known`.
  def reject(known : Set[String]) : Unit =
    keys.filterNot(known).sorted.foreach(k =>
      fail(s"unknown key '${at(k)}' " +
        s"(${known.toSeq.sorted.map(path + _).mkString(", ")})"))

  def str(key : String) : String      = typed(key, "a string")(table.getString(one(key)))
  def array(key : String) : TomlArray = typed(key, "an array")(table.getArray(one(key)))

  def sub(key : String) : Conf =
    Conf(typed(key, "a table")(table.getTable(one(key))), where, at(key) + ".")

  // An array of tables, each a Conf whose path carries its index.
  def subs(key : String) : Seq[Conf] = {
    val a = array(key)
    (0 until a.size).map { i =>
      val p = s"${at(key)}[$i]"
      Conf(try a.getTable(i) catch { case NonFatal(_) => fail(s"$p: expected a table") },
           where, p + ".")
    }
  }

  /** A table of tables, by name. */
  def named(key : String) : Seq[(String, Conf)] = {
    val t = sub(key)
    t.keys.sorted.map(k => k -> t.sub(k))
  }

  // A table of tables keyed by position, dense from 0.
  def indexed(key : String) : Seq[Conf] = {
    val t  = sub(key)
    val ns = t.keys.map(k => Try(k.toInt).getOrElse(
      t.fail(s"'${t.at(k)}' is not a position"))).sorted
    ns.zipWithIndex.find { case (n, i) => n != i }.foreach { case (_, i) =>
      t.fail(s"${at(key)} skips $i: positions run 0..${ns.size - 1}")
    }
    ns.map(i => t.sub(i.toString))
  }

  def int(key : String) : Int = {
    val v = typed(key, "an integer")(table.getLong(one(key)))
    if (!v.longValue.isValidInt) fail(s"${at(key)} must fit in 32 bits")
    v.intValue
  }

  def dbl(key : String) : Double = {
    need(key)
    try table.getDouble(one(key)).doubleValue
    catch { case NonFatal(_) =>
      // An integer literal is a number too.
      try table.getLong(one(key)).doubleValue
      catch { case NonFatal(_) => fail(s"${at(key)} must be a number") }
    }
  }

  // Keys are literal, never dotted paths: a coupling keys an edge as "q0,q1".
  private def one(key : String) = java.util.Collections.singletonList(key)

  private def need(key : String) : Unit = if (!has(key)) fail(s"no '${at(key)}'")

  private def typed[T](key : String, what : String)(value : => T) : T = {
    need(key)
    try value catch { case NonFatal(_) => fail(s"${at(key)} must be $what") }
  }
}

object Conf {
  // Fails in the name of a config file, for a caller without its Conf.
  def fail(where : String, msg : String) : Nothing =
    throw new ConfigError(s"$where: $msg")

  def read(path : String) : Conf = parse(slurp(path), path)

  def parse(text : String, where : String) : Conf = {
    val toml = Toml.parse(text)
    if (!toml.errors.isEmpty)
      throw new ConfigError(
        s"$where: ${toml.errors.asScala.map(_.toString).mkString("; ")}")
    Conf(toml, where)
  }

  private def slurp(path : String) : String =
    try new String(Files.readAllBytes(Paths.get(path)), "UTF-8")
    catch {
      case _ : java.nio.file.NoSuchFileException =>
        throw new ConfigError(s"$path: no such file")
      case e : java.io.IOException =>
        throw new ConfigError(s"$path: ${e.getMessage}")
    }
}
