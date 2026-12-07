// SPDX-License-Identifier: GPL-2.0-only
// The Python-module emitter: the registries behind the C headers as the
// constants the Python tools import.

package qpx.gen

class PyModule(banner : String) {
  private val sb = new StringBuilder
  sb ++= s"# $banner\n"

  // One aligned group of constants, preceded by a blank line.
  def consts(entries : Seq[(String, String)]) : this.type = {
    if (entries.isEmpty) return this
    val w = entries.map(_._1.length).max
    sb ++= "\n"
    for ((n, v) <- entries) sb ++= s"${n.padTo(w, ' ')} = $v\n"
    this
  }

  /** A registry as constants plus a number-to-name map for diagnostics. */
  def registry(prefix : String, name : String,
               entries : Seq[(String, Int)]) : this.type = {
    consts(entries.map { case (n, v) => s"$prefix$n" -> v.toString })
    sb ++= s"\n$name = {\n"
    for ((n, v) <- entries) sb ++= s"    $v: ${'"'}$n${'"'},\n"
    sb ++= "}\n"
    this
  }

  /** A registry added to one an imported module defines. */
  def extend(prefix : String, name : String,
             entries : Seq[(String, Int)]) : this.type = {
    consts(entries.map { case (n, v) => s"$prefix$n" -> v.toString })
    sb ++= s"\n$name = {\n    **$name,\n"
    for ((n, v) <- entries) sb ++= s"    $v: ${'"'}$n${'"'},\n"
    sb ++= "}\n"
    this
  }

  def raw(text : String) : this.type = {
    sb ++= s"\n$text\n"
    this
  }

  def result : String = sb.toString
}
